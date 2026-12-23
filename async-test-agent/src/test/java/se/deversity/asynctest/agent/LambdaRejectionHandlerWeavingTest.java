package se.deversity.asynctest.agent;

import com.example.agentfixture.LambdaRejectionBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;

import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A {@code ThreadPoolExecutor} whose rejection handler is a lambda or a method reference, through
 * the real weaver (#1238). The handler's class is hidden and never woven, so before, such a pool's
 * tasks were left unwrapped. The weaver sees where the handler is made, and that its body is a
 * method of the class being woven; only then is the pool wrapped for.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it
 * its own JVM.
 */
@Tag("e2e")
class LambdaRejectionHandlerWeavingTest {

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    /** Fills {@code pool}, and returns whether the queued task sits in it as a wrapper. */
    private static void refuseOne(LambdaRejectionBean bean, ThreadPoolExecutor pool, boolean wrapped,
                                  List<Runnable> refused, String why) {
        CountDownLatch release = new CountDownLatch(1);
        Runnable queued = () -> { };
        Runnable third = () -> { };
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
        try {
            bean.execute(pool, () -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            bean.execute(pool, queued);
            bean.execute(pool, third);

            if (wrapped) {
                assertNotSame(queued, pool.getQueue().peek(), why);
            } else {
                assertSame(queued, pool.getQueue().peek(), why);
            }
            assertEquals(List.of(third), refused, "the handler is handed the caller's task, wrapped or not");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a pool with a lambda handler is wrapped for, and the lambda sees the caller's task")
    void aLambdaHandlerSeesTheCallersTask() {
        LambdaRejectionBean bean = new LambdaRejectionBean();
        refuseOne(bean, bean.withLambda(7L), true, bean.refused,
                "the lambda's body is a method of the woven class, so it can be handed the task itself");
    }

    @Test
    @DisplayName("a task the handler puts into the queue itself is wrapped again, and stays the caller's to read")
    void aTaskTheHandlerQueuesIsWrapped() throws InterruptedException {
        LambdaRejectionBean bean = new LambdaRejectionBean();
        ThreadPoolExecutor pool = bean.withRequeueing();
        requeuedByTheHandler(bean, pool, task -> bean.execute(pool, task));
    }

    @Test
    @DisplayName("so is one given to the pool through an Executors wrapper (#2242 review)")
    void aTaskTheHandlerQueuesBehindAWrapperIsWrapped() throws InterruptedException {
        LambdaRejectionBean bean = new LambdaRejectionBean();
        ThreadPoolExecutor pool = bean.withRequeueing();
        ExecutorService wrapper = Executors.unconfigurableExecutorService(pool);
        requeuedByTheHandler(bean, pool, task -> bean.execute(wrapper, task));
    }

    private static void requeuedByTheHandler(LambdaRejectionBean bean, ThreadPoolExecutor pool,
                                             Consumer<Runnable> execute) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(1);
        Runnable refused = ran::countDown;
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
        try {
            bean.execute(pool, () -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            execute.accept(() -> { });
            execute.accept(refused);

            assertEquals(List.of(refused), bean.refused, "premise: the handler was handed the caller's task");
            assertEquals(List.of(refused), bean.queued(pool), "premise: and queued it");
            assertNotSame(refused, pool.getQueue().peek(), "unwrapped, the task runs as a thread of no run");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
        assertTrue(ran.await(10, TimeUnit.SECONDS));
        pool.shutdown();
    }

    @Test
    @DisplayName("so is one with a reference to a private method of the woven class")
    void aPrivateReferenceSeesTheCallersTask() {
        LambdaRejectionBean bean = new LambdaRejectionBean();
        refuseOne(bean, bean.withPrivateReference(), true, bean.refused,
                "nothing can override the method, so what runs is what was rewritten");
    }

    @Test
    @DisplayName("a reference to a method an unwoven subclass overrides keeps the pool unwrapped")
    void anOverridableReferenceIsLeftAlone() {
        List<Runnable> seen = new CopyOnWriteArrayList<>(); // not "refused": the bean has a field of that name
        LambdaRejectionBean bean = new LambdaRejectionBean() {
            @Override
            protected void keepOverridable(Runnable task, ThreadPoolExecutor pool) {
                seen.add(task);
            }
        };
        refuseOne(bean, bean.withOverridableReference(), false, seen,
                "the override would be handed the wrapper");
    }

    @Test
    @DisplayName("a lambda handler made in an unwoven class keeps the pool unwrapped")
    void aHandlerFromAnUnwovenClassIsLeftAlone() {
        List<Runnable> refused = new CopyOnWriteArrayList<>();
        LambdaRejectionBean bean = new LambdaRejectionBean();
        refuseOne(bean, bean.withHandler((task, pool) -> refused.add(task)), false, refused,
                "nothing rewrote the lambda's body, so it would be handed the wrapper");
    }
}
