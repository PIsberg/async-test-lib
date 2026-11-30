package se.deversity.asynctest.agent;

import com.example.agentfixture.PollShapesBean;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.dynamic.DynamicType;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Both tables that substitute {@code poll()} hand an unchecked call site the hook's
 * {@code Unchecked} twin and keep the plain hook for a checked one (#1278). Read off the woven
 * bytes, with the two tables applied in the agent's order.
 */
class UncheckedPollWeavingTest {

    private static byte[] woven() throws IOException {
        // The class loader's locator, so the type pool resolves Queue and BlockingQueue for the
        // tables' assignability checks.
        DynamicType.Builder<?> builder = new ByteBuddy().redefine(PollShapesBean.class);
        for (AsmVisitorWrapper wrapper : CollectionAccessWeaver.substitutions(AgentCollectionHooks.class)) {
            builder = builder.visit(wrapper);
        }
        for (AsmVisitorWrapper wrapper : CollectionAccessWeaver.concurrencySubstitutions(AgentConcurrencyUtilHooks.class)) {
            builder = builder.visit(wrapper);
        }
        return builder.make().getBytes();
    }

    private static List<String> pollHooksIn(byte[] woven, String method) {
        List<String> hooks = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!method.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        if (hook.toLowerCase(java.util.Locale.ROOT).contains("poll")) {
                            hooks.add(hook);
                        }
                    }
                };
            }
        }, 0);
        return hooks;
    }

    @Test
    void anUncheckedPollTakesTheUncheckedTwinOnEitherTable() throws IOException {
        byte[] woven = woven();
        assertEquals(List.of("queuePollUnchecked"), pollHooksIn(woven, "uncheckedCall"));
        assertEquals(List.of("queuePollUnchecked"), pollHooksIn(woven, "uncheckedThroughALocal"));
        assertEquals(List.of("pollUnchecked"), pollHooksIn(woven, "uncheckedBlocking"));
    }

    @Test
    void aCheckedPollKeepsThePlainHook() throws IOException {
        byte[] woven = woven();
        assertEquals(List.of("queuePoll"), pollHooksIn(woven, "checkedIfNull"));
        assertEquals(List.of("queuePoll"), pollHooksIn(woven, "checkedLoop"));
        assertEquals(List.of("poll"), pollHooksIn(woven, "checkedBlocking"));
        assertEquals(List.of("queuePoll"), pollHooksIn(woven, "discarded"));
    }

    @Test
    void everyPollHookHasAnUncheckedTwinWithTheSameSignature() throws NoSuchMethodException {
        Method plain = AgentCollectionHooks.class.getMethod("queuePoll", Queue.class);
        assertEquals(plain.getReturnType(),
                AgentCollectionHooks.class.getMethod("queuePollUnchecked", Queue.class).getReturnType());
        AgentCollectionHooks.class.getMethod("queuePollUnchecked", Queue.class, Object.class);
        Method blocking = AgentConcurrencyUtilHooks.class.getMethod("poll", BlockingQueue.class);
        assertEquals(blocking.getReturnType(),
                AgentConcurrencyUtilHooks.class.getMethod("pollUnchecked", BlockingQueue.class).getReturnType());
    }
}
