package se.deversity.asynctest.agent;

import com.example.agentfixture.PollShapesBean;
import com.example.agentfixture.PollShapesBean.DrainingPool;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.dynamic.DynamicType;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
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
        return woven(PollShapesBean.class);
    }

    private static byte[] woven(Class<?> type) throws IOException {
        // The class loader's locator, so the type pool resolves Queue and BlockingQueue for the
        // tables' assignability checks.
        DynamicType.Builder<?> builder = new ByteBuddy().redefine(type);
        for (AsmVisitorWrapper wrapper : CollectionAccessWeaver.substitutions(AgentCollectionHooks.class)) {
            builder = builder.visit(wrapper);
        }
        for (AsmVisitorWrapper wrapper : CollectionAccessWeaver.concurrencySubstitutions(AgentConcurrencyUtilHooks.class)) {
            builder = builder.visit(wrapper);
        }
        // Last, as in the agent: the outermost wrapper, whose calls the tables' analysis reads.
        builder = builder.visit(PoolTaskWeaver.of(AgentConcurrencyUtilHooks.class));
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

    /** The hook of a completion service's {@code poll()} has no twin: a call of one would not link. */
    @Test
    void anUncheckedPollOfACompletionServiceKeepsItsHook() throws IOException {
        byte[] woven = woven();
        assertEquals(List.of("completionPoll"), pollHooksIn(woven, "uncheckedCompletion"));
        assertEquals(List.of("completionPoll"), pollHooksIn(woven, "uncheckedCompletionThroughALocal"));
        assertEquals(List.of("pollUnchecked"), pollHooksIn(woven, "uncheckedDelay"));
    }

    @Test
    void everyHookAPollIsHandedToExists() throws IOException {
        List<String> missing = new ArrayList<>();
        new ClassReader(woven()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        for (Class<?> hooks : List.of(AgentCollectionHooks.class, AgentConcurrencyUtilHooks.class)) {
                            if (owner.equals(hooks.getName().replace('.', '/')) && Arrays.stream(hooks.getMethods())
                                    .noneMatch(m -> m.getName().equals(hook) && Type.getMethodDescriptor(m).equals(desc))) {
                                missing.add(method + ": " + hook + desc);
                            }
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of(), missing);
    }

    @Test
    void aCheckedPollKeepsThePlainHook() throws IOException {
        byte[] woven = woven();
        assertEquals(List.of("queuePoll"), pollHooksIn(woven, "checkedIfNull"));
        assertEquals(List.of("queuePoll"), pollHooksIn(woven, "checkedLoop"));
        assertEquals(List.of("poll"), pollHooksIn(woven, "checkedBlocking"));
        assertEquals(List.of("queuePoll"), pollHooksIn(woven, "discarded"));
    }

    /** The call the pool weaver puts before the cast hands the poll's result back: it is no null test. */
    @Test
    void aPollBehindTheCastHookOfAPoolThatReadsItsQueueIsStillJudged() throws IOException {
        byte[] woven = woven(DrainingPool.class);
        assertEquals(List.of("pollUnchecked"), pollHooksIn(woven, "runNext"));
        assertEquals(List.of("poll"), pollHooksIn(woven, "runNextIfAny"));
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
