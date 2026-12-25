package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;

import java.util.concurrent.FutureTask;

/**
 * Has each {@code done()} a woven {@code FutureTask} subclass declares say first that the task is done (#1307).
 *
 * <p>The JDK calls it on the thread that made the task done, after a waiting {@code get} may have returned. What the work
 * did comes before that {@code get}'s caller, what {@code done()} does need not, and only at its start can the two be told
 * apart. So this weaver inserts {@code ALOAD 0; INVOKESTATIC futureTaskDone(FutureTask)V} there. Stack-neutral, no branch
 * and no handler, so frames stay valid and only maxStack grows.
 */
final class FutureTaskDoneWeaver implements AsmVisitorWrapper {

    static final String DONE = "futureTaskDone";
    static final String DESCRIPTOR = "(Ljava/util/concurrent/FutureTask;)V";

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
            return new FutureTaskDoneWeaver(Type.getInternalName(hooks));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no FutureTask hook on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
    }

    /** {@return whether {@code type} is a {@code FutureTask} subclass; one that cannot be resolved is not} */
    private static boolean isFutureTask(TypeDescription type) {
        try {
            return !type.isInterface() && type.isAssignableTo(FutureTask.class);
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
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
        if (!isFutureTask(instrumentedType)) {
            return classVisitor;
        }
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (delegate == null || !"done".equals(name) || !"()V".equals(descriptor)
                        || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) != 0) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 0);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, DONE, DESCRIPTOR, false);
                    }
                };
            }
        };
    }
}
