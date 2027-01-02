package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * Hands the receiver of each {@code close()} call to the library before the call, so a lock its
 * owner releases on close is not reported as leaked (#1986).
 *
 * <p>Chronicle Map's query context hands out a write lock and releases it in its own
 * {@code close()}, never through {@code unlock()}, so the lock substitution saw every acquire and
 * no release. The library decides which held locks a close releases; this weaver only reports the
 * close. Before an {@code INVOKEVIRTUAL} or {@code INVOKEINTERFACE} of {@code close()V} whose owner,
 * as written at the call site, is outside the JDK, or is {@code AutoCloseable} or
 * {@code Closeable} itself, it inserts a {@code DUP} of the receiver and an {@code INVOKESTATIC} of
 * {@code lockOwnerClosing(Object)}. That leaves the operand stack as it found it and adds no
 * branch, so frames stay valid and only {@code maxStack} grows. A JDK type's own {@code close()}
 * releases no lock a user took, and {@code ExecutorService.close()} is substituted elsewhere.
 *
 * <p>The same hook records the close of a JDK file, zip, deflater or inflater for the close-race
 * feed, since a call typed {@code Closeable} matches no row of that table (#2206).
 */
final class LockOwnerCloseWeaver extends InstructionWeaver {

    /** The hook a {@code close()} call's receiver is handed to. */
    static final String HOOK = "lockOwnerClosing";

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/Object;)V";

    private final String hookOwner;

    private LockOwnerCloseWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hook on {@code hooks}}
     *
     * @param hooks the class holding the hook, resolved in the weaving class loader; one missing it
     *              is a version skew between agent and library, refused here rather than woven
     *              into a call that would fail inside user code
     */
    static LockOwnerCloseWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(HOOK, Object.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no lock owner close hook on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new LockOwnerCloseWeaver(Type.getInternalName(hooks));
    }

    /**
     * {@return whether a {@code close()} on {@code owner}, an internal name, may release a lock}
     *
     * @param owner the call site's owner type
     */
    static boolean mayOwnALock(String owner) {
        if ("java/lang/AutoCloseable".equals(owner) || "java/io/Closeable".equals(owner)) {
            return true;
        }
        return !owner.startsWith("java/") && !owner.startsWith("javax/") && !owner.startsWith("jdk/")
                && !owner.startsWith("sun/") && !owner.startsWith("com/sun/");
    }

    @Override
    MethodVisitor weaving(String name, MethodVisitor delegate) {
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitMethodInsn(int opcode, String owner, String called,
                                        String calledDescriptor, boolean isInterface) {
                if ((opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE)
                        && "close".equals(called) && "()V".equals(calledDescriptor)
                        && mayOwnALock(owner)) {
                    super.visitInsn(Opcodes.DUP);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HOOK,
                            HOOK_DESCRIPTOR, false);
                }
                super.visitMethodInsn(opcode, owner, called, calledDescriptor, isInterface);
            }
        };
    }
}
