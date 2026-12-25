package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.MethodInsnNode;
import se.deversity.asynctest.AgentThreadHooks;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pre-scan reads a class's own bytes and says, for each {@code poll()} call, whether the call
 * site dereferences the result without testing it (#1278). Every doubt must read as checked, so the
 * documented fix, a poll tested for null, stays silent.
 */
class QueuePollAnalysisTest {

    private static Map<String, List<Boolean>> verdicts() throws IOException {
        try (InputStream in = QueuePollAnalysisTest.class.getClassLoader()
                .getResourceAsStream("com/example/agentfixture/PollShapesBean.class")) {
            assertNotNull(in, "fixture class must be on the test class path");
            return QueuePollAnalysis.uncheckedByMethod(in.readAllBytes());
        }
    }

    private static boolean unchecked(Map<String, List<Boolean>> all, String method) {
        List<List<Boolean>> here = all.entrySet().stream()
                .filter(e -> e.getKey().startsWith(method + "(")).map(Map.Entry::getValue).toList();
        assertEquals(1, here.size(), "one method named " + method + ": " + all);
        assertEquals(1, here.get(0).size(), "one poll in " + method);
        return here.get(0).get(0);
    }

    @Test
    void aPollWhoseResultIsDereferencedUntestedIsUnchecked() throws IOException {
        Map<String, List<Boolean>> all = verdicts();
        for (String method : List.of("uncheckedCall", "uncheckedThroughALocal", "uncheckedField",
                "uncheckedBlocking", "uncheckedClosed")) {
            assertEquals(true, unchecked(all, method), method + " dereferences the poll untested");
        }
    }

    /** {@return a class with a method per call, in which that takes a polled thread} */
    private static byte[] handingAPolledThreadTo(List<MethodInsnNode> calls) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "polls/Threads", null, "java/lang/Object", null);
        for (int i = 0; i < calls.size(); i++) {
            MethodInsnNode call = calls.get(i);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_STATIC, call.name + i, "(Ljava/util/Queue;)V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Queue", "poll", "()Ljava/lang/Object;", true);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Thread");
            Type[] takes = Type.getArgumentTypes(call.desc);
            for (int j = 1; j < takes.length; j++) {
                mv.visitInsn(takes[j] == Type.LONG_TYPE ? Opcodes.LCONST_0
                        : takes[j].getSort() == Type.OBJECT ? Opcodes.ACONST_NULL : Opcodes.ICONST_0);
            }
            call.accept(mv);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void aHookInPlaceOfACallOnAThreadDereferencesIt() {
        List<MethodInsnNode> replacing = new ArrayList<>();
        for (Method hook : AgentThreadHooks.class.getMethods()) {
            Class<?>[] takes = hook.getParameterTypes();
            if (takes.length > 0 && takes[0] == Thread.class && replacesACallOnAThread(hook)) {
                replacing.add(new MethodInsnNode(Opcodes.INVOKESTATIC, Type.getInternalName(AgentThreadHooks.class),
                        hook.getName(), Type.getMethodDescriptor(hook), false));
            }
        }
        assertTrue(replacing.size() >= 9, "the thread table has nine such rows or more: " + replacing.size());
        Map<String, List<Boolean>> all = QueuePollAnalysis.uncheckedByMethod(handingAPolledThreadTo(replacing));
        assertEquals(replacing.size(), all.size());
        all.forEach((method, verdicts) -> assertEquals(List.of(true), verdicts, method));
        MethodInsnNode another = new MethodInsnNode(Opcodes.INVOKESTATIC, Type.getInternalName(AgentThreadHooks.class),
                "threadConstructed", "(Ljava/lang/Thread;)V", false);
        assertEquals(List.of(List.of(false)),
                List.copyOf(QueuePollAnalysis.uncheckedByMethod(handingAPolledThreadTo(List.of(another))).values()));
    }

    /** {@return whether {@code hook} is named after an instance method of a thread, and takes what that takes} */
    private static boolean replacesACallOnAThread(Method hook) {
        Class<?>[] takes = Arrays.copyOfRange(hook.getParameterTypes(), 1, hook.getParameterCount());
        return Arrays.stream(Thread.class.getMethods()).anyMatch(method -> !Modifier.isStatic(method.getModifiers())
                && hook.getName().equals("thread" + Character.toUpperCase(method.getName().charAt(0)) + method.getName().substring(1))
                && Arrays.equals(takes, method.getParameterTypes()));
    }

    @Test
    void aPollTestedOrHandedOnIsChecked() throws IOException {
        Map<String, List<Boolean>> all = verdicts();
        for (String method : List.of("checkedIfNull", "checkedLoop", "checkedBlocking", "discarded",
                "passedOn", "returned", "requiredNonNull")) {
            assertEquals(false, unchecked(all, method),
                    method + " tests, discards or hands on the result, so the check is not relied on");
        }
    }
}
