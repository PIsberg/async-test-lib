package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.LockOrderValidator;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code ConcurrentHashMap} keeps the bin of a key locked while the function of a {@code compute} runs, so for
 * {@code LOCK_ORDER} the key is a lock like any other (#2344). The hooks are called as the agent weaves them. The two sides
 * run one after the other, each on its own thread inside one run: overlapping, they could really deadlock.
 */
@DisplayName("a map function's bin is a lock in LOCK_ORDER (#2344)")
class AgentMapBinFeedsLockOrderTest {

    private final Map<Object, Object> cache = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    /** Runs each side as a worker of one run, in turn, and returns what the validator says. */
    private static LockOrderValidator.LockOrderReport after(Runnable... sides) throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.LOCK_ORDER}).build());
        for (Runnable side : sides) {
            Thread worker = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    side.run();
                } finally {
                    AsyncTestContext.uninstall();
                }
            });
            worker.start();
            worker.join();
        }
        return context.lockOrderValidator.validateLockOrder();
    }

    private static Object holding(ReentrantLock taken, Runnable action) {
        AgentLockHooks.lock(taken);
        try {
            action.run();
            return 1;
        } finally {
            AgentLockHooks.unlock(taken);
        }
    }

    private static void nothing() {
        // the lock is what counts
    }

    /** The one side of every pair here: the function of {@code key} takes the lock. */
    private Runnable lockingInCompute(Object key) {
        return () -> AgentCollectionHooks.mapCompute(cache, key, (k, old) -> holding(lock, AgentMapBinFeedsLockOrderTest::nothing));
    }

    private Runnable withTheLock(Runnable action) {
        return () -> holding(lock, action);
    }

    private static void assertInverted(LockOrderValidator.LockOrderReport report) {
        assertEquals(1, report.inconsistentOrderings.size(), report::toString);
        assertTrue(report.toString().contains("ConcurrentHashMap key@1"), report::toString);
        assertTrue(report.toString().contains("ReentrantLock@1"), report::toString);
        assertTrue(report.toString().contains("while the function of compute"), "what that lock is: " + report);
    }

    private static void assertSilent(LockOrderValidator.LockOrderReport report) {
        assertFalse(report.hasIssues(), report::toString);
    }

    @Test
    @DisplayName("a lock taken in compute, and compute called with the lock held")
    void computeBothWaysRound() throws InterruptedException {
        assertInverted(after(lockingInCompute("EUR"),
                withTheLock(() -> AgentCollectionHooks.mapCompute(cache, "EUR", (k, old) -> 2))));
    }

    @Test
    @DisplayName("computeIfAbsent, computeIfPresent and merge hold the key too")
    void theOtherFunctions() throws InterruptedException {
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> {
            cache.remove("EUR");
            AgentCollectionHooks.mapComputeIfAbsent(cache, "EUR", k -> 2);
        })));
        assertInverted(after(lockingInCompute("EUR"),
                withTheLock(() -> AgentCollectionHooks.mapComputeIfPresent(cache, "EUR", (k, old) -> 2))));
        assertInverted(after(lockingInCompute("EUR"),
                withTheLock(() -> AgentCollectionHooks.mapMerge(cache, "EUR", 2, (old, added) -> added))));
    }

    @Test
    @DisplayName("a put, a remove or a replace waits for the function as well")
    void callsWithoutAFunction() throws InterruptedException {
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapPut(cache, "EUR", 2))));
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapPutAll(cache, Map.of("EUR", 2)))));
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapRemove(cache, "EUR"))));
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapRemove(cache, "EUR", 1))));
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapReplace(cache, "EUR", 2))));
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapReplace(cache, "EUR", 1, 2))));
        assertInverted(after(lockingInCompute("EUR"), withTheLock(() -> {
            cache.remove("EUR");
            AgentCollectionHooks.mapPutIfAbsent(cache, "EUR", 2);
        })));
    }

    @Test
    @DisplayName("two maps that update each other")
    void twoMaps() throws InterruptedException {
        Map<Object, Object> other = new ConcurrentHashMap<>();
        LockOrderValidator.LockOrderReport report = after(
                () -> AgentCollectionHooks.mapCompute(cache, "EUR", (k, old) -> AgentCollectionHooks.mapPut(other, "SEK", 1)),
                () -> AgentCollectionHooks.mapCompute(other, "SEK", (k, old) -> AgentCollectionHooks.mapPut(cache, "EUR", 1)));

        assertEquals(1, report.inconsistentOrderings.size(), report::toString);
    }

    @Test
    @DisplayName("a thread the body started is a prompt")
    void aStartedThread() throws InterruptedException {
        LockOrderValidator.LockOrderReport report = after(() -> {
            Thread started = new Thread(lockingInCompute("EUR"));
            AgentThreadHooks.threadStart(started);
            try {
                started.join(); // before the other side, or the two do deadlock; not a woven join, so it orders nothing
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            withTheLock(() -> AgentCollectionHooks.mapPut(cache, "EUR", 2)).run();
        });

        assertTrue(report.inconsistentOrderings.isEmpty(), report::toString);
        assertEquals(1, report.orderingsOnStartedThreads.size(), report::toString);
    }

    @Test
    @DisplayName("silent: the same order twice")
    void oneOrder() throws InterruptedException {
        assertSilent(after(lockingInCompute("EUR"), lockingInCompute("EUR")));
        Runnable put = withTheLock(() -> AgentCollectionHooks.mapPut(cache, "EUR", 2));
        assertSilent(after(put, put));
    }

    @Test
    @DisplayName("silent: two keys, which may be in two bins, and two maps")
    void anotherKeyOrMap() throws InterruptedException {
        Map<Object, Object> other = new ConcurrentHashMap<>();

        assertSilent(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapPut(cache, "SEK", 2))));
        assertSilent(after(lockingInCompute("EUR"), withTheLock(() -> AgentCollectionHooks.mapPut(other, "EUR", 2))));
    }

    @Test
    @DisplayName("silent: computeIfAbsent and putIfAbsent of a key that is there, which wait for nobody")
    void aKeyThatIsThere() throws InterruptedException {
        assertSilent(after(lockingInCompute("EUR"),
                withTheLock(() -> AgentCollectionHooks.mapComputeIfAbsent(cache, "EUR", k -> 2)),
                withTheLock(() -> AgentCollectionHooks.mapPutIfAbsent(cache, "EUR", 2))));
    }

    @Test
    @DisplayName("silent: a skip list map, whose compute locks nothing")
    void aMapWithoutBins() throws InterruptedException {
        Map<Object, Object> sorted = new ConcurrentSkipListMap<>();

        assertSilent(after(
                () -> AgentCollectionHooks.mapCompute(sorted, "EUR", (k, old) -> holding(lock, AgentMapBinFeedsLockOrderTest::nothing)),
                withTheLock(() -> AgentCollectionHooks.mapPut(sorted, "EUR", 2))));
    }

    @Test
    @DisplayName("silent: two locks in opposite orders inside functions of one key, which never overlap")
    void theKeyKeepsTheTwoApart() throws InterruptedException {
        ReentrantLock second = new ReentrantLock();

        assertSilent(after(
                () -> AgentCollectionHooks.mapCompute(cache, "EUR", (k, old) ->
                        holding(lock, () -> holding(second, AgentMapBinFeedsLockOrderTest::nothing))),
                () -> AgentCollectionHooks.mapCompute(cache, "EUR", (k, old) ->
                        holding(second, () -> holding(lock, AgentMapBinFeedsLockOrderTest::nothing)))));
    }

    @Test
    @DisplayName("silent: the lock is taken again inside a function called with the lock held")
    void theLockIsHeldAlready() throws InterruptedException {
        Runnable reentrant = withTheLock(() -> lockingInCompute("EUR").run());

        assertSilent(after(reentrant, reentrant));
    }
}
