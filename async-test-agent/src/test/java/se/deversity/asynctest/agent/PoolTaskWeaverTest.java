package se.deversity.asynctest.agent;

import com.example.agentfixture.LambdaRejectionBean;
import com.example.agentfixture.EagerPoolBean;
import com.example.agentfixture.EagerPoolBean.TaskQueue;
import com.example.agentfixture.PassingOnThreadPoolBean.DeeperPool;
import com.example.agentfixture.PassingOnThreadPoolBean.PassingOnPool;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which methods {@link PoolTaskWeaver} rewrites, and the local each one's task is in (#1173). */
class PoolTaskWeaverTest {

    private static final int PROTECTED = Opcodes.ACC_PROTECTED;

    @Test
    @DisplayName("a pool subclass's beforeExecute and afterExecute, and a handler's rejectedExecution, are rewritten")
    void theThreeMethodsAreSites() {
        PoolTaskWeaver.Site before = PoolTaskWeaver.site(true, false, PROTECTED, "beforeExecute",
                "(Ljava/lang/Thread;Ljava/lang/Runnable;)V");
        assertNotNull(before);
        assertEquals(2, before.slot(), "this, the worker, then the task");
        PoolTaskWeaver.Site after = PoolTaskWeaver.site(true, false, PROTECTED, "afterExecute",
                "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V");
        assertNotNull(after);
        assertEquals(1, after.slot());
        PoolTaskWeaver.Site rejected = PoolTaskWeaver.site(false, true, Opcodes.ACC_PUBLIC, "rejectedExecution",
                "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V");
        assertNotNull(rejected);
        assertEquals(1, rejected.slot());
    }

    @Test
    @DisplayName("the same names elsewhere, static, abstract or with another descriptor are left alone")
    void othersAreNotSites() {
        assertNull(PoolTaskWeaver.site(false, true, PROTECTED, "beforeExecute",
                "(Ljava/lang/Thread;Ljava/lang/Runnable;)V"), "a handler's beforeExecute is no pool's");
        assertNull(PoolTaskWeaver.site(true, false, Opcodes.ACC_PUBLIC, "rejectedExecution",
                "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V"), "a pool is no handler");
        assertNull(PoolTaskWeaver.site(true, false, PROTECTED | Opcodes.ACC_STATIC, "beforeExecute",
                "(Ljava/lang/Thread;Ljava/lang/Runnable;)V"));
        assertNull(PoolTaskWeaver.site(true, false, PROTECTED | Opcodes.ACC_ABSTRACT, "afterExecute",
                "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V"));
        assertNull(PoolTaskWeaver.site(true, false, PROTECTED, "afterExecute", "(Ljava/lang/Runnable;)V"));
        assertNull(PoolTaskWeaver.site(true, true, PROTECTED, "execute", "(Ljava/lang/Runnable;)V"),
                "an execute override is handed the caller's task, and wraps it at its super call");
    }

    @Test
    @DisplayName("a method a lambda handler may be written as is rewritten at its task, after what it captures (#1238)")
    void lambdaBodiesAreSites() {
        int lambda = Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
        String handled = "Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V";
        PoolTaskWeaver.Site plain = PoolTaskWeaver.handlerBody(lambda | Opcodes.ACC_STATIC, "lambda$new$0", "(" + handled);
        assertNotNull(plain);
        assertEquals(0, plain.slot(), "static, nothing captured");
        PoolTaskWeaver.Site capturing = PoolTaskWeaver.handlerBody(lambda, "lambda$new$1", "(JLjava/lang/String;" + handled);
        assertNotNull(capturing);
        assertEquals(4, capturing.slot(), "this, a two-slot long and a String come first");
        assertNull(PoolTaskWeaver.handlerBody(Opcodes.ACC_PUBLIC, "<init>", "(" + handled),
                "a constructor's parameters are its caller's, not a pool's");
        assertNull(PoolTaskWeaver.handlerBody(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "refused", "(" + handled));
        assertNull(PoolTaskWeaver.handlerBody(Opcodes.ACC_PUBLIC | Opcodes.ACC_NATIVE, "refused", "(" + handled));
        assertNull(PoolTaskWeaver.handlerBody(lambda, "lambda$new$2", "(Ljava/lang/Runnable;)V"));
    }

    private static final String BEAN = "com/example/agentfixture/LambdaRejectionBean";
    private static final String HANDLED = "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V";
    private static final String MAKES_HANDLER = "(L" + BEAN + ";)Ljava/util/concurrent/RejectedExecutionHandler;";

    /** What {@code makesAHandlerOf} says of a {@code rejectedExecution} linked to {@code body} in the bean. */
    private static boolean marked(String factory, String makes, String owner, String name, String descriptor) {
        return PoolTaskWeaver.makesAHandlerOf(TypeDescription.ForLoadedType.of(LambdaRejectionBean.class),
                "rejectedExecution", makes,
                new Handle(Opcodes.H_INVOKESTATIC, factory, "metafactory", "()V", false),
                "the interface's own type", new Handle(Opcodes.H_INVOKESPECIAL, owner, name, descriptor, false));
    }

    @Test
    @DisplayName("only a handler made of this class's own method, which nothing can override, is marked (#1238)")
    void onlyAHandlerOfThisClassIsMarked() {
        String lambdas = "java/lang/invoke/LambdaMetafactory";
        assertTrue(marked(lambdas, MAKES_HANDLER, BEAN, "keep", HANDLED), "a private method of the woven class");
        assertFalse(marked(lambdas, MAKES_HANDLER, BEAN, "keepOverridable", HANDLED), "a subclass may override it");
        assertFalse(marked(lambdas, MAKES_HANDLER, "com/example/Other", "keep", HANDLED),
                "nothing says that class was rewritten");
        assertFalse(marked(lambdas, MAKES_HANDLER, BEAN, "keep", "()V"), "another method of that name");
        assertFalse(marked(lambdas, "()Lcom/example/OwnHandler;", BEAN, "keep", HANDLED),
                "an interface of the program's own, which no pool takes");
        assertFalse(marked("com/example/OwnFactory", MAKES_HANDLER, BEAN, "keep", HANDLED),
                "another factory may call anything");
    }

    /** The hooks of a library from before #1238. */
    public static final class OlderHooks {
        private static volatile String woven = "";

        public static Runnable poolTask(Runnable task) {
            return task;
        }

        public static void poolTaskOverrideWoven(String className) {
            woven = className;
        }
    }

    /** A pool with an override the older hooks know, and a handler they do not. */
    static class LoggingPool extends ThreadPoolExecutor {
        LoggingPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (task, pool) -> { });
        }

        @Override
        protected void beforeExecute(Thread worker, Runnable task) {
            super.beforeExecute(worker, task);
        }
    }

    private static String woven(Class<?> type, Class<?> hooks) {
        return new String(new ByteBuddy().redefine(type).visit(PoolTaskWeaver.of(hooks)).make().getBytes(),
                StandardCharsets.ISO_8859_1);
    }

    @Test
    @DisplayName("with a library from before #1238 the overrides are still rewritten and no handler is marked")
    void anOlderLibraryGetsNoCallItLacks() {
        assertTrue(woven(LoggingPool.class, AgentConcurrencyUtilHooks.class).contains("rejectionHandlerMade"));
        assertTrue(woven(LambdaRejectionBean.class, AgentConcurrencyUtilHooks.class).contains("rejectionHandlerMade"));
        assertTrue(woven(LambdaRejectionBean.class, AgentConcurrencyUtilHooks.class).contains(PoolTaskWeaver.REFUSING_HOOK),
                "a handler says whether its pool is shut down (#2290)");
        assertFalse(woven(PassingOnPool.class, AgentConcurrencyUtilHooks.class).contains(PoolTaskWeaver.REFUSING_HOOK),
                "which a pool's own methods do not");

        String pool = woven(LoggingPool.class, OlderHooks.class);
        assertTrue(pool.contains("poolTask"), "the override it does know hands over the caller's task");
        assertEquals(LoggingPool.class.getName(), OlderHooks.woven, "and the library is told so");
        assertFalse(pool.contains("rejectionHandlerMade"), "the call would fail inside user code");
        assertFalse(woven(LambdaRejectionBean.class, OlderHooks.class).contains("rejectionHandlerMade"));
        assertFalse(woven(LambdaRejectionBean.class, OlderHooks.class).contains(PoolTaskWeaver.REFUSING_HOOK));
    }

    /** What {@code superCall} says of a super call in the bean's {@code type}. */
    private static PoolTaskWeaver.SuperCall superCall(Class<?> type, String owner, String name, String descriptor) {
        return PoolTaskWeaver.superCall(TypeDescription.ForLoadedType.of(type), owner, name, descriptor);
    }

    @Test
    @DisplayName("a super call that reaches the pool's own execute, remove or shutdownNow goes through a hook (#1238)")
    void superCallsThatReachThePoolAreRewritten() {
        String pool = "java/util/concurrent/ThreadPoolExecutor";
        String overriding = "com/example/agentfixture/PassingOnThreadPoolBean$PassingOnPool";
        String run = "(Ljava/lang/Runnable;)V";
        PoolTaskWeaver.SuperCall execute = superCall(PassingOnPool.class, pool, "execute", run);
        assertNotNull(execute);
        assertEquals("(Ljava/util/concurrent/ThreadPoolExecutor;Ljava/lang/Runnable;Ljava/lang/invoke/MethodHandle;)V",
                execute.hookDescriptor());
        assertNotNull(superCall(PassingOnPool.class, pool, "remove", "(Ljava/lang/Runnable;)Z"));
        assertNotNull(superCall(PassingOnPool.class, pool, "shutdownNow", "()Ljava/util/List;"));
        assertNotNull(superCall(PassingOnPool.class, pool, "shutdown", "()V"));
        assertNull(superCall(PassingOnPool.class, pool, "submit", run), "a method that takes no queued task");
        assertNull(superCall(DeeperPool.class, overriding, "execute", run), "it reaches the override above it");
        assertNull(superCall(PassingOnPool.class, overriding, "execute", run), "a method of its own");
        assertNull(superCall(LeakyTimer.class, "java/util/concurrent/ScheduledThreadPoolExecutor", "execute", run),
                "a scheduled pool has an execute of its own, which queues no wrapper");
        assertNotNull(superCall(LeakyTimer.class, "java/util/concurrent/ScheduledThreadPoolExecutor", "shutdown", "()V"),
                "and a shutdown that passes on to the pool's");
        assertNull(superCall(LambdaRejectionBean.class, "java/lang/Object", "execute", run), "no pool");
    }

    @Test
    @DisplayName("a queue subclass's super offer and put go through a hook, and so does nothing else of it (#2229)")
    void superCallsOfAPoolsQueueAreRewritten() {
        String queue = "java/util/concurrent/LinkedBlockingQueue";
        PoolTaskWeaver.SuperCall offer = superCall(TaskQueue.class, queue, "offer", "(Ljava/lang/Object;)Z");
        assertNotNull(offer);
        assertEquals("(Ljava/util/concurrent/BlockingQueue;Ljava/lang/Object;Ljava/lang/invoke/MethodHandle;)Z",
                offer.hookDescriptor());
        assertNotNull(superCall(TaskQueue.class, queue, "put", "(Ljava/lang/Object;)V"));
        assertNull(superCall(TaskQueue.class, queue, "poll", "()Ljava/lang/Object;"));
        assertNull(superCall(SortedTasks.class, "java/util/concurrent/PriorityBlockingQueue", "offer",
                "(Ljava/lang/Object;)Z"), "a pool with such a queue is given no wrapper (#2227)");
        assertTrue(woven(TaskQueue.class, AgentConcurrencyUtilHooks.class).contains("superQueueOffer"));
        assertFalse(woven(TaskQueue.class, OlderHooks.class).contains("superQueueOffer"));
    }

    /** A queue that compares its tasks. */
    static class SortedTasks extends PriorityBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean offer(Runnable task) {
            return super.offer(task);
        }
    }

    @Test
    @DisplayName("a cast after a getQueue reaches the queue itself, and one elsewhere is untouched")
    void aCastOfAPoolsQueueIsRewritten() {
        assertTrue(woven(EagerPoolBean.ForcingPool.class, AgentConcurrencyUtilHooks.class).contains("queueBehindView"));
        assertFalse(woven(EagerPoolBean.ForcingPool.class, OlderHooks.class).contains("queueBehindView"));
        assertFalse(woven(EagerPoolBean.PuttingPool.class, AgentConcurrencyUtilHooks.class).contains("queueBehindView"));
    }

    /** A scheduler that is asked for the future of each task. */
    static class DecoratingTimer extends ScheduledThreadPoolExecutor {
        DecoratingTimer() {
            super(1);
        }

        @Override
        protected <V> RunnableScheduledFuture<V> decorateTask(Runnable task, RunnableScheduledFuture<V> future) {
            return super.decorateTask(task, future);
        }
    }

    @Test
    @DisplayName("the decorateTask of a scheduler is handed the caller's task, when the library can be told so (#2294)")
    void aDecorateTaskIsRewritten() {
        assertEquals(List.of(1, 1), PoolTaskWeaver.SCHEDULER_SITES.stream().map(PoolTaskWeaver.Site::slot).toList());
        for (PoolTaskWeaver.Site site : PoolTaskWeaver.SCHEDULER_SITES) {
            assertEquals(site, PoolTaskWeaver.decorator(PROTECTED, site.name(), site.descriptor()));
            assertNull(PoolTaskWeaver.decorator(PROTECTED | Opcodes.ACC_STATIC, site.name(), site.descriptor()));
        }
        assertNull(PoolTaskWeaver.decorator(PROTECTED, "decorateTask", "(Ljava/lang/Runnable;)V"));
        assertTrue(woven(DecoratingTimer.class, AgentConcurrencyUtilHooks.class).contains("poolTask"));
        assertFalse(woven(DecoratingTimer.class, OlderHooks.class).contains("poolTask"),
                "a library that is not told goes on giving the scheduler no wrapper");
        assertFalse(OlderHooks.woven.equals(DecoratingTimer.class.getName()));
    }

    /** A scheduled pool that overrides {@code execute}. */
    static class LeakyTimer extends ScheduledThreadPoolExecutor {
        LeakyTimer() {
            super(1);
        }

        @Override
        public void execute(Runnable task) {
            super.execute(task);
        }
    }

    @Test
    @DisplayName("every hook a super call is rewritten to exists with that descriptor (#1238)")
    void theSuperCallHooksExist() {
        for (PoolTaskWeaver.SuperCall call : PoolTaskWeaver.SUPER_CALLS) {
            assertTrue(Arrays.stream(AgentConcurrencyUtilHooks.class.getMethods())
                            .anyMatch(hook -> hook.getName().equals(call.hook())
                                    && Type.getMethodDescriptor(hook).equals(call.hookDescriptor())),
                    call.hook() + call.hookDescriptor());
        }
        assertTrue(woven(PassingOnPool.class, AgentConcurrencyUtilHooks.class).contains("superExecute"));
        assertFalse(woven(PassingOnPool.class, OlderHooks.class).contains("superExecute"),
                "a library from before the hook gets no call to it");
    }

    @Test
    @DisplayName("a hooks class missing a hook is refused as a version skew")
    void missingHooksAreRefused() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> PoolTaskWeaver.of(Object.class));
        assertTrue(e.getMessage().contains("agent and library versions disagree"), e.getMessage());
    }
}
