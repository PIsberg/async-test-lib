package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentCoroutineHooks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link CoroutineStartWeaver} puts into kotlinx's {@code AbstractCoroutine} (#2205). The class
 * is built here with the two {@code start} methods the real one has, its own and the {@code Job}'s,
 * since the agent's tests have no Kotlin.
 */
class CoroutineStartWeaverTest {

    private static final String START = "(Lkotlinx/coroutines/CoroutineStart;Ljava/lang/Object;"
            + "Lkotlin/jvm/functions/Function2;)V";

    @Test
    @DisplayName("start(CoroutineStart, ...) tells the hook first; Job.start() is left alone")
    void onlyTheDispatchingStartIsMarked() {
        Map<String, List<String>> calls = weave();

        assertEquals(List.of("ALOAD 0", "coroutineStarting(Ljava/lang/Object;)V", "ALOAD 1", "invoke"),
                calls.get("start" + START));
        assertEquals(List.of("ALOAD 1", "invoke"), calls.get("start()Z"));
    }

    @Test
    @DisplayName("a library without the hook is refused at install")
    void aLibraryWithoutTheHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> CoroutineStartWeaver.of(Object.class));
    }

    @Test
    @DisplayName("a module that cannot read the library is not woven")
    void aModuleThatCannotReadTheLibraryIsLeftAlone() {
        CoroutineStartWeaver weaver = CoroutineStartWeaver.of(AgentCoroutineHooks.class);

        assertTrue(weaver.reachableFrom(null), "no module known: unnamed");
        assertTrue(weaver.reachableFrom(CoroutineStartWeaverTest.class.getModule()), "an unnamed module reads all");
        assertFalse(weaver.reachableFrom(Object.class.getModule()), "java.base does not read the library");
    }

    private static Map<String, List<String>> weave() {
        ClassWriter source = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        source.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                CoroutineStartWeaver.ABSTRACT_COROUTINE.replace('.', '/'), null, "java/lang/Object", null);
        for (String descriptor : List.of(START, "()Z")) {
            MethodVisitor code = source.visitMethod(Opcodes.ACC_PUBLIC, "start", descriptor, null, null);
            code.visitCode();
            code.visitVarInsn(Opcodes.ALOAD, 1);
            code.visitMethodInsn(Opcodes.INVOKESTATIC, "kotlinx/coroutines/CoroutineStart", "invoke",
                    "(Ljava/lang/Object;)V", false);
            if (descriptor.endsWith("Z")) {
                code.visitInsn(Opcodes.ICONST_1);
                code.visitInsn(Opcodes.IRETURN);
            } else {
                code.visitInsn(Opcodes.RETURN);
            }
            code.visitMaxs(0, 0);
            code.visitEnd();
        }
        source.visitEnd();

        ClassWriter woven = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        new ClassReader(source.toByteArray())
                .accept(CoroutineStartWeaver.of(AgentCoroutineHooks.class).visitor(woven), 0);

        Map<String, List<String>> seen = new LinkedHashMap<>();
        new ClassReader(woven.toByteArray()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                List<String> code = new ArrayList<>();
                seen.put(name + descriptor, code);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitVarInsn(int opcode, int local) {
                        code.add("ALOAD " + local);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called, String desc, boolean itf) {
                        code.add(CoroutineStartWeaver.HOOK.equals(called) ? called + desc : called);
                    }
                };
            }
        }, 0);
        return seen;
    }
}
