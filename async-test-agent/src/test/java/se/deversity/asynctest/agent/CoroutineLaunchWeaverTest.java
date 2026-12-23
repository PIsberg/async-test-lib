package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which calls {@link CoroutineLaunchWeaver} follows (#2193), and what it inserts after them. The
 * calls are built here in the shape kotlinc gives a launch, since the agent's tests have no Kotlin.
 */
class CoroutineLaunchWeaverTest {

    private static final String SCOPE = "Lkotlinx/coroutines/CoroutineScope;";
    private static final String TAIL = "Lkotlin/coroutines/CoroutineContext;Lkotlinx/coroutines/CoroutineStart;"
            + "Lkotlin/jvm/functions/Function2;";
    private static final String LAUNCH = "(" + SCOPE + TAIL + ")Lkotlinx/coroutines/Job;";
    private static final String LAUNCH_DEFAULT = "(" + SCOPE + TAIL + "ILjava/lang/Object;)Lkotlinx/coroutines/Job;";
    private static final String ASYNC = "(" + SCOPE + TAIL + ")Lkotlinx/coroutines/Deferred;";

    @Test
    @DisplayName("launch, async and their $default bridges on BuildersKt are followed; nothing else")
    void launches() {
        assertTrue(CoroutineLaunchWeaver.launches(Opcodes.INVOKESTATIC, CoroutineLaunchWeaver.OWNER, "launch", LAUNCH));
        assertTrue(CoroutineLaunchWeaver.launches(Opcodes.INVOKESTATIC, CoroutineLaunchWeaver.OWNER, "launch$default",
                LAUNCH_DEFAULT));
        assertTrue(CoroutineLaunchWeaver.launches(Opcodes.INVOKESTATIC, CoroutineLaunchWeaver.OWNER, "async", ASYNC));
        assertFalse(CoroutineLaunchWeaver.launches(Opcodes.INVOKESTATIC, CoroutineLaunchWeaver.OWNER, "runBlocking",
                "(Lkotlin/coroutines/CoroutineContext;Lkotlin/jvm/functions/Function2;)Ljava/lang/Object;"));
        assertFalse(CoroutineLaunchWeaver.launches(Opcodes.INVOKESTATIC, "kotlinx/coroutines/JobKt", "Job",
                "(Lkotlinx/coroutines/Job;)Lkotlinx/coroutines/CompletableJob;"),
                "a Job() runs nothing itself");
        assertFalse(CoroutineLaunchWeaver.launches(Opcodes.INVOKEVIRTUAL, CoroutineLaunchWeaver.OWNER, "launch", LAUNCH));
    }

    @Test
    @DisplayName("after a launch: DUP, the call site, the hook, and the original code goes on")
    void insertsAfterTheCall() {
        ClassWriter source = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        source.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/example/Refresher", null, "java/lang/Object", null);
        MethodVisitor mv = source.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "start", "()V", null, null);
        mv.visitCode();
        Label line = new Label();
        mv.visitLabel(line);
        mv.visitLineNumber(42, line);
        for (int i = 0; i < 4; i++) {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, CoroutineLaunchWeaver.OWNER, "launch", LAUNCH, false);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        source.visitEnd();

        ClassWriter woven = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        new ClassReader(source.toByteArray()).accept(new ClassVisitor(Opcodes.ASM9, woven) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new CoroutineLaunchWeaver.LaunchVisitor(
                        super.visitMethod(access, name, descriptor, signature, exceptions),
                        "se/deversity/asynctest/AgentCoroutineHooks", "com.example.Refresher." + name);
            }
        }, 0);

        List<String> seen = new ArrayList<>();
        new ClassReader(woven.toByteArray()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.DUP || opcode == Opcodes.POP) {
                            seen.add(opcode == Opcodes.DUP ? "DUP" : "POP");
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        seen.add("LDC " + value);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called, String desc, boolean itf) {
                        seen.add(called);
                    }
                };
            }
        }, 0);
        assertEquals(List.of("launch", "DUP", "LDC com.example.Refresher.start:42", "coroutineLaunched", "POP"), seen);
    }

    @Test
    @DisplayName("a library without the hook is refused at install")
    void aLibraryWithoutTheHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> CoroutineLaunchWeaver.of(Object.class));
    }
}
