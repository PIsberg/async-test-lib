package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.FutureTask;

/**
 * Has each {@code done()} a woven {@code FutureTask} subclass declares say first that the task is done (#1307).
 *
 * <p>The JDK calls it on the thread that made the task done, after a waiting {@code get} may have returned. What the work
 * did comes before that {@code get}'s caller, what {@code done()} does need not, and only at its start can the two be told
 * apart. So this weaver inserts {@code ALOAD 0; INVOKESTATIC futureTaskDone(FutureTask)V} there. Stack-neutral, no branch
 * and no handler, so frames stay valid and only maxStack grows.
 *
 * <p>A task without a {@code done()} is done once its {@code run()}, {@code set} or {@code setException} returned, and what a
 * subclass does after that is its own (#2299). Each {@code super.run()} there, and each {@code set} or {@code setException} the
 * class makes on itself or its superclass, becomes an {@code LDC} of that method as a method handle and an {@code INVOKESTATIC}
 * of the hook that performs it: {@code superTaskRun}, {@code taskSet}, {@code taskSetException}. So does a {@code super.run()}
 * of a {@code Thread} subclass ({@code superThreadRun}), which may be running a task inside the JDK. A hook takes what the call
 * took plus the handle and returns nothing, as the call did. A class file older than Java 7 cannot hold a method handle and
 * keeps its calls.
 */
final class FutureTaskDoneWeaver implements AsmVisitorWrapper {

    static final String DONE = "futureTaskDone";
    static final String DESCRIPTOR = "(Ljava/util/concurrent/FutureTask;)V";

    private static final String HANDLE = "Ljava/lang/invoke/MethodHandle;";

    /**
     * A method that may make a task done, whose call is performed by a hook.
     *
     * @param onItself whether a call that is no super call counts too
     */
    record Settling(Class<?> of, String name, String descriptor, boolean onItself, String hook) {

        String hookDescriptor() {
            return "(" + Type.getDescriptor(of) + descriptor.substring(1, descriptor.indexOf(')')) + HANDLE + ")V";
        }
    }

    /** The calls that are performed by a hook. A {@code run()} on itself is the call of {@code CollectionAccessWeaver}'s table. */
    static final List<Settling> SETTLING = List.of(
            new Settling(FutureTask.class, "run", "()V", false, "superTaskRun"),
            new Settling(FutureTask.class, "set", "(Ljava/lang/Object;)V", true, "taskSet"),
            new Settling(FutureTask.class, "setException", "(Ljava/lang/Throwable;)V", true, "taskSetException"),
            new Settling(Thread.class, "run", "()V", false, "superThreadRun"));

    private final String hookOwner;

    private FutureTaskDoneWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hook on {@code hooks}}
     *
     * @param hooks the class holding the hook, resolved in the weaving class loader; one without it is a version skew
     *              between agent and library, refused here rather than woven into a call that would fail inside user code
     */
    static FutureTaskDoneWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(DONE, FutureTask.class);
            hooks.getMethod("superTaskRun", FutureTask.class, MethodHandle.class);
            hooks.getMethod("taskSet", FutureTask.class, Object.class, MethodHandle.class);
            hooks.getMethod("taskSetException", FutureTask.class, Throwable.class, MethodHandle.class);
            hooks.getMethod("superThreadRun", Thread.class, MethodHandle.class);
            return new FutureTaskDoneWeaver(Type.getInternalName(hooks));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no FutureTask hook on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
    }

    /** {@return whether {@code type} is a subclass of {@code of}; one that cannot be resolved is not} */
    private static boolean isA(TypeDescription type, Class<?> of) {
        try {
            return !type.isInterface() && type.isAssignableTo(of);
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
    }

    /**
     * {@return the call that a hook performs, or {@code null}}
     *
     * @param task     whether the class making it is a {@code FutureTask} subclass, or else a {@code Thread} subclass
     * @param onItself whether the call names that class
     */
    private static @Nullable Settling settling(boolean task, int opcode, boolean onItself, String name, String descriptor) {
        boolean superCall = opcode == Opcodes.INVOKESPECIAL && !onItself; // or it is one of a private method
        for (Settling call : SETTLING) {
            if (task == (call.of() == FutureTask.class) && call.name().equals(name) && call.descriptor().equals(descriptor)
                    && (superCall || (call.onItself() && opcode == Opcodes.INVOKEVIRTUAL && onItself))) {
                return call;
            }
        }
        return null;
    }

    @Override
    public int mergeWriter(int flags) {
        return flags | ClassWriter.COMPUTE_MAXS;
    }

    @Override
    public int mergeReader(int flags) {
        return flags;
    }

    @Override
    public ClassVisitor wrap(TypeDescription instrumentedType,
                             ClassVisitor classVisitor,
                             Implementation.Context implementationContext,
                             TypePool typePool,
                             FieldList<FieldDescription.InDefinedShape> fields,
                             MethodList<?> methods,
                             int writerFlags,
                             int readerFlags) {
        boolean task = isA(instrumentedType, FutureTask.class);
        // A worker of a fork-join pool runs no task it was constructed around.
        if (!task && (!isA(instrumentedType, Thread.class) || isA(instrumentedType, ForkJoinWorkerThread.class))) {
            return classVisitor;
        }
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            private boolean holdsHandles;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                holdsHandles = (version & 0xFFFF) >= Opcodes.V1_7;
                super.visit(version, access, name, signature, superName, interfaces);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                boolean done = task && "done".equals(name) && "()V".equals(descriptor)
                        && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) == 0;
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (done) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, DONE, DESCRIPTOR, false);
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method, String type, boolean isInterface) {
                        Settling call = holdsHandles
                                ? settling(task, opcode, owner.equals(instrumentedType.getInternalName()), method, type) : null;
                        if (call == null) {
                            super.visitMethodInsn(opcode, owner, method, type, isInterface);
                            return;
                        }
                        super.visitLdcInsn(new Handle(opcode == Opcodes.INVOKESPECIAL ? Opcodes.H_INVOKESPECIAL
                                : Opcodes.H_INVOKEVIRTUAL, owner, method, type, false));
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, call.hook(), call.hookDescriptor(), false);
                    }
                };
            }
        };
    }
}
