package se.deversity.asynctest.agent;

import com.example.agentfixture.TurnTakingCounterBean;
import com.example.agentfixture.TurnTakingCounterBean.Update;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An atomic updated with a get and then a set loses nothing when each update is over before the next
 * begins, and {@code AtomicNonAtomicUpdateDetector} says so only when something other than the
 * atomic orders them (#2300): judged end to end, weaver, hooks and detector.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM and this one needs
 * {@code fields=true} for the atomics and {@code collections=true} for the pool; {@code forkEvery=1}
 * gives it its own JVM. The barrier and the semaphore live in this class, which is not woven, so
 * neither orders anything in the library's eyes.
 */
@Tag("e2e")
class TurnTakingAtomicUpdateWeavingTest {

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
    }

    private interface Body {
        int run(TurnTakingCounterBean bean, ExecutorService pool) throws Exception;
    }

    /** Runs {@code body} as one worker of a run would, on a pool of two threads, and returns the report. */
    private static String reportOf(int expected, Body body) throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().includes(new DetectorType[] {DetectorType.ATOMIC_NON_ATOMIC_UPDATE}).build());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                int made = body.run(new TurnTakingCounterBean(), pool);
                var report = AsyncTestContext.atomicNonAtomicUpdateDetector().analyze();
                outcome.set(report.hasIssues() ? report.toString() : "");
                assertEquals(expected, made, "updates that were kept");
            } catch (Throwable t) { // NOPMD - reported to the test thread below
                outcome.set(t);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "run-worker");
        try {
            worker.start();
            worker.join(TimeUnit.SECONDS.toMillis(20));
            assertFalse(worker.isAlive(), "the worker did not finish");
        } finally {
            pool.shutdownNow();
        }
        if (outcome.get() instanceof Throwable failed) {
            throw new AssertionError("the worker failed, so nothing was measured", failed);
        }
        return (String) outcome.get();
    }

    @Test
    @DisplayName("tasks of which each is waited for before the next is submitted lose no update")
    void tasksThatTakeTurnsAreSilent() throws InterruptedException {
        for (Update how : Update.values()) {
            Set<Thread> threads = ConcurrentHashMap.newKeySet();
            assertEquals("", reportOf(4, (bean, pool) ->
                    bean.tasksInTurn(pool, how, () -> threads.add(Thread.currentThread()))), how.name());
            assertEquals(2, threads.size(), "one thread ran them all, so this shows nothing");
        }
    }

    @Test
    @DisplayName("threads of which each is joined before the next is started lose no update")
    void threadsThatTakeTurnsAreSilent() throws InterruptedException {
        for (Update how : Update.values()) {
            assertEquals("", reportOf(2, (bean, pool) -> bean.threadsInTurn(how)), how.name());
        }
    }

    @Test
    @DisplayName("two tasks under way at once are reported although neither update was in the other's way")
    void tasksThatHappenNotToOverlapAreReported() throws InterruptedException {
        // The second begins its update when the first has made its own, which the library is not told.
        for (Update how : Update.values()) {
            CyclicBarrier both = new CyclicBarrier(2);
            Semaphore turn = new Semaphore(1);
            String report = reportOf(2, (bean, pool) -> bean.tasksTogether(pool, how, () -> {
                meet(both);
                turn.acquireUninterruptibly();
            }, turn::release));
            assertTrue(report.contains("get+set sequence(s) from two threads of a round"), how + ", was: " + report);
        }
    }

    @Test
    @DisplayName("a value read before a task and stored after it is reported: the task's update is lost")
    void aStoreOfAValueReadTooEarlyIsReported() throws InterruptedException {
        String report = reportOf(1, (bean, pool) -> bean.readBeforeTheTask(pool));
        assertTrue(report.contains("get+set sequence(s) from two threads of a round"), "was: " + report);
    }

    private static void meet(CyclicBarrier both) {
        try {
            both.await(10, TimeUnit.SECONDS);
        } catch (Exception e) { // NOPMD - fails the worker, which fails the test
            throw new IllegalStateException(e);
        }
    }
}
