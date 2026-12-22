package se.deversity.asynctest.agent;

import java.io.OutputStream;
import java.io.Writer;
import java.util.Set;

import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/**
 * Tells the library when a thread is inside a method of an {@code OutputStream} or a {@code Writer} of
 * the woven code's own, so it can count the lock of the JDK wrapper that called it (#1982).
 *
 * <p>An {@code ALOAD 0} and a static call consuming it at the method's start and before each return: no
 * branch and no handler, so frames stay valid and only {@code maxStack} grows. A method that stores into
 * local 0 is left alone, as its monitor is (#1416).
 */
final class WrappedStreamBracket extends MethodVisitor {

    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";
    /** The methods a wrapper calls on the stream below it. */
    private static final Set<String> CALLED = Set.of("write", "append", "flush", "close");

    private WrappedStreamBracket(MethodVisitor delegate) {
        super(Opcodes.ASM9, delegate);
    }

    /** {@return whether {@code type} is an output stream or a writer; one that cannot be resolved is not} */
    static boolean isStream(TypeDescription type) {
        try {
            return !type.isInterface() && (type.isAssignableTo(OutputStream.class) || type.isAssignableTo(Writer.class));
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
    }

    /** {@return {@code delegate}, bracketed when a wrapper may call the stream's method {@code name}} */
    static MethodVisitor around(MethodVisitor delegate, int access, String name) {
        return CALLED.contains(name) && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) == 0
                ? new WrappedStreamBracket(delegate) : delegate;
    }

    @Override
    public void visitCode() {
        super.visitCode();
        call("wrappedStreamEntered");
    }

    @Override
    public void visitInsn(int opcode) {
        if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
            call("wrappedStreamExited");
        }
        super.visitInsn(opcode);
    }

    private void call(String hook) {
        super.visitVarInsn(Opcodes.ALOAD, 0);
        super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, hook, "(Ljava/lang/Object;)V", false);
    }
}
