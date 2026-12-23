package se.deversity.asynctest.agent;

import java.util.concurrent.locks.AbstractQueuedLongSynchronizer;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;

import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/**
 * Tells the library what the {@code tryAcquire} and {@code tryRelease} of a synchronizer of the woven code's
 * own answer, so what runs between the two counts as guarded by it (#2271, #2272).
 *
 * <p>Every way into such a mutex goes through these two: {@code acquire} and its variants, a {@code tryLock}
 * that calls {@code tryAcquire} itself, and a thread that comes back from a wait on its condition.
 *
 * <p>A DUP of the answer, an {@code ALOAD 0} and a static call before each return, and an {@code ALOAD 0} and
 * a call at the start of {@code tryRelease}: no branch and no handler, so frames stay valid and only
 * {@code maxStack} grows. A method that stores into local 0 is left alone, as its monitor is (#1416).
 */
final class SynchronizerBracket extends MethodVisitor {

    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    private final boolean releases;

    private SynchronizerBracket(MethodVisitor delegate, boolean releases) {
        super(Opcodes.ASM9, delegate);
        this.releases = releases;
    }

    /** {@return whether {@code type} extends one of the JDK's synchronizers; one that cannot be resolved does not} */
    static boolean isSynchronizer(TypeDescription type) {
        try {
            return !type.isInterface() && (type.isAssignableTo(AbstractQueuedSynchronizer.class)
                    || type.isAssignableTo(AbstractQueuedLongSynchronizer.class));
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
    }

    /** {@return {@code delegate}, bracketed when the method decides who has the synchronizer} */
    static MethodVisitor around(MethodVisitor delegate, int access, String name, String descriptor) {
        boolean releases = "tryRelease".equals(name);
        return (releases || "tryAcquire".equals(name)) && ("(I)Z".equals(descriptor) || "(J)Z".equals(descriptor))
                && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) == 0
                ? new SynchronizerBracket(delegate, releases) : delegate;
    }

    @Override
    public void visitCode() {
        super.visitCode();
        if (releases) {
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "synchronizerReleasing",
                    "(Ljava/lang/Object;)V", false);
        }
    }

    @Override
    public void visitInsn(int opcode) {
        if (opcode == Opcodes.IRETURN) {
            super.visitInsn(Opcodes.DUP);
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY,
                    releases ? "synchronizerReleased" : "synchronizerTried", "(ZLjava/lang/Object;)V", false);
        }
        super.visitInsn(opcode);
    }
}
