package se.deversity.asynctest.agent;

import com.example.agentfixture.EagerPoolBean;
import com.example.agentfixture.EagerPoolBean.AddingItsOwnPool;
import com.example.agentfixture.EagerPoolBean.DiscardingOldestPool;
import com.example.agentfixture.EagerPoolBean.EagerPool;
import com.example.agentfixture.HookedPoolBean;
import com.example.agentfixture.HookedPoolBean.HookedPool;
import com.example.agentfixture.HookedPoolBean.KeepingHandler;
import com.example.agentfixture.PassingOnThreadPoolBean;
import com.example.agentfixture.PassingOnThreadPoolBean.DeeperPool;
import com.example.agentfixture.PassingOnThreadPoolBean.PassingOnPool;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A {@code ThreadPoolExecutor} subclass that overrides {@code beforeExecute} and
 * {@code afterExecute}, with a rejection handler of its own, through the real weaver (#1173).
 * Before, such a pool's tasks were left unwrapped, since each override would have been handed the
 * wrapper; the agent now rewrites the overrides and the handler to be handed the caller's task, so
 * the pool is wrapped for like a plain one, and a woven {@code getQueue} shows the caller's tasks.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it
 * its own JVM.
 */
@Tag("e2e")
class PoolTaskOverrideWeavingTest {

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

    @Test
    @DisplayName("a pool with woven overrides and handler is wrapped for, and each sees the caller's task")
    void overridesAndHandlerSeeTheCallersTask() throws InterruptedException {
        HookedPoolBean bean = new HookedPoolBean();
        KeepingHandler handler = new KeepingHandler();
        HookedPool pool = new HookedPool(handler);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(1);
        Runnable blocker = () -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Runnable queued = ran::countDown;
        Runnable refused = () -> { };
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
        try {
            bean.execute(pool, blocker);
            bean.execute(pool, queued);
            bean.execute(pool, refused);

            assertNotSame(queued, pool.getQueue().peek(),
                    "the pool's own queue holds the wrapper that orders the task after its execute;"
                            + " before #1173 a pool with these overrides was left unwrapped");
            assertEquals(List.of(queued), bean.queued(pool), "woven code reads the caller's task");
            assertEquals(List.of(refused), handler.rejected, "the woven handler is handed the task itself");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
        assertTrue(ran.await(10, TimeUnit.SECONDS), "the queued task never ran");
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(List.of(blocker, queued), pool.before, "beforeExecute is handed each task itself");
        assertEquals(List.of(blocker, queued), pool.after, "afterExecute is handed each task itself");
    }

    /** Runs {@code whileBusy} with the pool's one thread busy, so the pool refuses every other task. */
    private static void whileBusy(EagerPool pool, Runnable whileBusy) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
        try {
            new EagerPoolBean().execute(pool, () -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            whileBusy.run();
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a task a pool queues itself once refused is wrapped for, and stays the caller's to read (#2229)")
    void aTaskThePoolQueuesItselfIsWrapped() throws InterruptedException {
        EagerPoolBean bean = new EagerPoolBean();
        for (EagerPool pool : EagerPoolBean.pools()) {
            String shape = pool.getClass().getSimpleName();
            CountDownLatch ran = new CountDownLatch(1);
            Runnable queued = ran::countDown;
            Runnable removed = () -> { };
            whileBusy(pool, () -> {
                bean.execute(pool, queued);
                bean.execute(pool, removed);

                assertEquals(2, pool.getQueue().size(), shape + ": premise, the pool queued both itself");
                assertNotSame(queued, pool.getQueue().peek(),
                        shape + ": unwrapped, the task runs as a thread of no run");
                assertEquals(List.of(queued, removed), bean.queued(pool), shape);
                assertTrue(bean.remove(pool, removed), shape + ": the caller names its own task");
            });
            assertTrue(ran.await(10, TimeUnit.SECONDS), shape + ": the queued task never ran");
        }
    }

    @Test
    @DisplayName("a task DiscardOldestPolicy hands back to a pool's own execute is wrapped once (#2242 review)")
    void aTaskTheDiscardOldestPolicyHandsBackIsWrappedOnce() throws InterruptedException {
        EagerPoolBean bean = new EagerPoolBean();
        DiscardingOldestPool pool = new DiscardingOldestPool();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(1);
        Runnable evicted = () -> { };
        Runnable kept = ran::countDown;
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
            bean.execute(pool, evicted);
            bean.execute(pool, kept);

            assertNotSame(kept, pool.getQueue().peek(), "the task is wrapped");
            assertEquals(List.of(kept), bean.queued(pool),
                    "wrapped twice, the woven getQueue showed the inner wrapper, not the caller's task");
            assertTrue(bean.remove(pool, kept), "the caller names its own task");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(1, ran.getCount(), "removed, the task never ran");
    }

    @Test
    @DisplayName("another task the pool's execute queues beside the caller's goes in as it is (#2229)")
    void aTaskOfThePoolsOwnIsLeftAlone() throws InterruptedException {
        AddingItsOwnPool pool = new AddingItsOwnPool();
        Runnable queued = () -> { };
        whileBusy(pool, () -> {
            new EagerPoolBean().execute(pool, queued);

            Runnable[] inQueue = pool.getQueue().toArray(new Runnable[0]);
            assertSame(pool.own, inQueue[0]);
            assertNotSame(queued, inQueue[1]);
        });
    }

    @Test
    @DisplayName("a pool that overrides execute, remove and shutdownNow is wrapped for at its super calls (#1238)")
    void overridesThatPassOnSeeTheCallersTask() {
        PassingOnThreadPoolBean bean = new PassingOnThreadPoolBean();
        for (PassingOnPool pool : List.of(new PassingOnPool(), new DeeperPool())) {
            CountDownLatch release = new CountDownLatch(1);
            Runnable blocker = () -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            Runnable first = () -> { };
            Runnable second = () -> { };
            Runnable refused = () -> { };
            AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
            try {
                bean.execute(pool, blocker);
                bean.execute(pool, first);
                bean.execute(pool, second);
                assertThrows(RejectedExecutionException.class, () -> bean.execute(pool, refused));

                assertNotSame(first, pool.getQueue().peek(), "the queue holds the wrapper");
                assertEquals(List.of(blocker, first, second, refused), pool.executed, "execute saw the tasks themselves");
                assertTrue(bean.remove(pool, first), "the caller names its own task");
                assertEquals(List.of(first), pool.removed, "and so does the remove it reaches");
                assertEquals(List.of(second), bean.shutdownNow(pool));
                assertEquals(List.of(second), pool.neverRan, "the override was given the task itself");
                if (pool instanceof DeeperPool deeper) {
                    assertEquals(pool.executed, deeper.deeper, "both overrides saw the same tasks");
                }
            } finally {
                release.countDown();
                AsyncTestContext.uninstall();
            }
        }
    }
}
