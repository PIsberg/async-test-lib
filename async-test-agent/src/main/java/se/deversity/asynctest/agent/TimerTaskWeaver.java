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

import java.util.TimerTask;

/**
 * Brackets the {@code run()} of each {@code java.util.TimerTask} subclass a woven class declares,
 * so the timer thread running it is attributed to the run that scheduled it (#1351).
 *
 * <p>A {@code Timer} runs its tasks on a thread the JDK starts in its constructor, which no woven
 * call hands a task to, so the thread's accesses were dropped. A task cannot be wrapped the way an
 * executor's is ({@code cancel()} and {@code scheduledExecutionTime()} live on the object the
 * caller holds), so the woven schedule records the task and its {@code run()} asks for the record:
 * this weaver inserts {@code ALOAD 0; INVOKESTATIC timerTaskStarting(TimerTask)V} at the method's
 * entry and the same with {@code timerTaskEnded} before each {@code RETURN}. Stack-neutral, no
 * branch and no handler, so frames stay valid and only maxStack grows. A run that throws skips the
 * end hook, and kills the timer thread with it.
 */
final class TimerTaskWeaver implements AsmVisitorWrapper {

    static final String STARTING = "timerTaskStarting";
    static final String ENDED = "timerTaskEnded";
    static final String DESCRIPTOR = "(Ljava/util/TimerTask;)V";

    private final String hookOwner;

    private TimerTaskWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks, resolved in the weaving class loader; one missing
     *              either is a version skew between agent and library, refused here rather than
     *              woven into a call that would fail inside user code
     */
    static TimerTaskWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(STARTING, TimerTask.class);
            hooks.getMethod(ENDED, TimerTask.class);
            return new TimerTaskWeaver(Type.getInternalName(hooks));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no timer task hooks on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
    }

    /** {@return whether {@code type} is a concrete {@code TimerTask} subclass; one that cannot be resolved is not} */
    static boolean isTimerTask(TypeDescription type) {
        try {
            return !type.isInterface() && !type.represents(TimerTask.class) && type.isAssignableTo(TimerTask.class);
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
        if (!isTimerTask(instrumentedType)) {
            return classVisitor;
        }
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (delegate == null || !"run".equals(name) || !"()V".equals(descriptor)
                        || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 0);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, STARTING, DESCRIPTOR, false);
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, ENDED, DESCRIPTOR, false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        };
    }
}
