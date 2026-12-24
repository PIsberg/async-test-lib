package se.deversity.asynctest.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.BitSet;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which {@code getAndSet} calls are taken for ones whose answer nobody looks at, by what a compiler puts behind them. */
class DroppedAnswersTest {

    private static final String REFERENCE = "java/util/concurrent/atomic/AtomicReference";

    @Test
    @DisplayName("an answer is dropped when all that happens to it is a POP")
    void anAnswerThatOnlyMeetsAPop() {
        assertEquals("dropped", answerOf(code -> code.visitInsn(Opcodes.POP)), "as javac compiles a statement");
        assertEquals("dropped", answerOf(code -> {
            code.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
            code.visitInsn(Opcodes.POP);
        }), "as kotlinc compiles a statement");
        assertEquals("dropped", answerOf(code -> {
            Label shared = new Label();
            code.visitJumpInsn(Opcodes.GOTO, shared);
            code.visitVarInsn(Opcodes.ASTORE, 1); // the other branch
            code.visitLabel(shared);
            code.visitInsn(Opcodes.POP);
        }), "as kotlinc compiles the last statement of a branch");
    }

    @Test
    @DisplayName("an answer that goes anywhere else is looked at")
    void anAnswerThatGoesSomewhere() {
        assertEquals("looked at", answerOf(code -> code.visitVarInsn(Opcodes.ASTORE, 1)), "into a variable");
        assertEquals("looked at", answerOf(code -> {
            code.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
            code.visitVarInsn(Opcodes.ASTORE, 1);
        }), "into a variable, cast");
        assertEquals("looked at", answerOf(code -> {
            code.visitInsn(Opcodes.DUP);
            code.visitVarInsn(Opcodes.ASTORE, 1);
            code.visitInsn(Opcodes.POP);
        }), "into a variable as well");
        assertEquals("looked at", answerOf(code -> {
            Label itself = new Label();
            code.visitLabel(itself);
            code.visitJumpInsn(Opcodes.GOTO, itself);
        }), "nowhere, for ever");
    }

    /** Makes a method with one {@code getAndSet} and {@code behind} it. */
    private static String answerOf(Consumer<MethodVisitor> behind) {
        ClassWriter type = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, "Made", null, "java/lang/Object", null); // which needs no frames
        MethodVisitor code = type.visitMethod(Opcodes.ACC_STATIC, "replace", "(L" + REFERENCE + ";)V", null, null);
        code.visitCode();
        code.visitVarInsn(Opcodes.ALOAD, 0);
        code.visitInsn(Opcodes.ACONST_NULL);
        code.visitMethodInsn(Opcodes.INVOKEVIRTUAL, REFERENCE, "getAndSet", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        behind.accept(code);
        code.visitInsn(Opcodes.RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        type.visitEnd();
        BitSet dropped = DroppedAnswers.byMethod(type.toByteArray()).getOrDefault("replace(L" + REFERENCE + ";)V", new BitSet());
        return dropped.get(0) ? "dropped" : "looked at";
    }
}
