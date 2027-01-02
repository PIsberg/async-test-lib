package se.deversity.asynctest.agent;

import java.util.function.BiPredicate;

import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

import org.jspecify.annotations.Nullable;

/**
 * Gives a weaver the method references that a static initializer keeps in a constant, and nothing else of it (#2381).
 *
 * <p>The collection calls of a static initializer are left alone, since no other thread can see what it builds, and so
 * is a reference it uses itself: {@code stream.collect(ArrayList::new, List::add, List::addAll)} fills a list nobody
 * has yet. One it stores in a static field is called later, by any thread, from a class the JVM makes and nobody can
 * weave.
 *
 * <p>That a reference is kept shows only at the {@code PUTSTATIC} after it. There this inserts a {@code POP} and lets
 * the weaver make the reference again, its own way. So only one that captures nothing is followed, and only where the
 * {@code PUTSTATIC} comes next: each instruction that can leave something else on the stack, and each label, where
 * another path may have, ends the wait.
 */
final class KeptReferences extends MethodVisitor {

    private final MethodVisitor weaver;

    private final BiPredicate<Handle, Object[]> followed;

    /** Makes the reference that was the last instruction again, through the weaver. */
    private @Nullable Runnable again;

    /** The descriptor of what that reference is. */
    private String type = "";

    /**
     * @param delegate what the initializer is written to
     * @param weaver   the visitor that weaves other methods, writing to {@code delegate} as well
     * @param followed whether the weaver changes a reference, by its bootstrap method and arguments
     */
    KeptReferences(MethodVisitor delegate, MethodVisitor weaver, BiPredicate<Handle, Object[]> followed) {
        super(Opcodes.ASM9, delegate);
        this.weaver = weaver;
        this.followed = followed;
    }

    @Override
    public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap, Object... arguments) {
        super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
        boolean follows = descriptor.startsWith("()") && followed.test(bootstrap, arguments);
        again = follows ? () -> weaver.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments) : null;
        type = descriptor.substring(2);
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        if (again != null && opcode == Opcodes.PUTSTATIC && type.equals(descriptor)) {
            super.visitInsn(Opcodes.POP);
            again.run();
        }
        again = null;
        super.visitFieldInsn(opcode, owner, name, descriptor);
    }

    @Override
    public void visitInsn(int opcode) {
        again = null;
        super.visitInsn(opcode);
    }

    @Override
    public void visitVarInsn(int opcode, int varIndex) {
        again = null;
        super.visitVarInsn(opcode, varIndex);
    }

    @Override
    public void visitTypeInsn(int opcode, String name) {
        again = null;
        super.visitTypeInsn(opcode, name);
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
        again = null;
        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
    }

    @Override
    public void visitLdcInsn(Object value) {
        again = null;
        super.visitLdcInsn(value);
    }

    @Override
    public void visitJumpInsn(int opcode, Label label) {
        again = null;
        super.visitJumpInsn(opcode, label);
    }

    @Override
    public void visitLabel(Label label) {
        again = null;
        super.visitLabel(label);
    }
}
