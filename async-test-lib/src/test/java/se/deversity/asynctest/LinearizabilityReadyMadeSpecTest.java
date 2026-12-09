package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.LinearizabilityChecker.Op;
import se.deversity.asynctest.LinearizabilityChecker.Verdict;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static se.deversity.asynctest.LinearizabilityChecker.NO_RESPONSE;

/**
 * The ready-made specs (#1719) and a spec with more than one correct answer (#1737), both ways: the
 * broken object is reported and the correct one is not. The bad timing is forced with
 * {@link AsyncTestContext#rendezvous()}, so no case depends on chance.
 */
class LinearizabilityReadyMadeSpecTest {

    private static Op op(String name, Object argument, Object result, long invoke, long response) {
        return new Op("t", name, argument, result, invoke, response);
    }

    private static Verdict check(SequentialSpec<?> spec, Op... ops) {
        return LinearizabilityChecker.check(List.of(ops), spec, LinearizabilityChecker.DEFAULT_BUDGET);
    }

    private static AsyncFindings run(Runnable body) throws Throwable {
        return AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(3).useVirtualThreads(false)
                .timeoutMs(60_000).licenseMockMode(true).build(), body::run);
    }

    private static void assertNotLinearizable(AsyncFindings findings) {
        findings.assertReported("Linearizability");
        assertTrue(findings.violationsFrom("Linearizability").stream()
                .anyMatch(v -> v.message().contains("is not linearizable")),
                findings.violationsFrom("Linearizability").toString());
    }

    // --- more than one correct answer (#1737)

    /** A cache that may return a value up to two ticks after a newer one was written. */
    private static final class TimeToLive implements SequentialSpec<List<Integer>> {
        private static final int TICKS = 2;

        /** {@return the state: the time, then pairs of a value and the time it was replaced} */
        @Override
        public List<Integer> initial() {
            return new ArrayList<>(List.of(0, 0, Integer.MAX_VALUE));
        }

        @Override
        public List<Integer> copy(List<Integer> state) {
            return new ArrayList<>(state);
        }

        @Override
        public Object apply(List<Integer> state, String operation, Object argument) {
            if (operation.equals("tick")) {
                state.set(0, state.get(0) + 1);
            } else if (operation.equals("write")) {
                state.set(state.size() - 1, state.get(0));
                state.add((Integer) argument);
                state.add(Integer.MAX_VALUE);
            }
            return null;
        }

        @Override
        public boolean accepts(List<Integer> state, String operation, Object argument, Object result) {
            if (!operation.equals("read")) {
                return Objects.equals(apply(state, operation, argument), result);
            }
            for (int i = 1; i < state.size(); i += 2) {
                if (state.get(i).equals(result) && state.get(i + 1) > state.get(0) - TICKS) {
                    return true;
                }
            }
            return false;
        }
    }

    @Test
    void anOldValueWithinItsTimeLimitIsAccepted() {
        assertEquals(Verdict.LINEARIZABLE, check(new TimeToLive(), op("write", 7, null, 1, 2),
                op("tick", null, null, 3, 4), op("read", null, 0, 5, 6), op("read", null, 7, 7, 8)));
    }

    @Test
    void anOldValuePastItsTimeLimitIsReported() {
        assertEquals(Verdict.NOT_LINEARIZABLE, check(new TimeToLive(), op("write", 7, null, 1, 2),
                op("tick", null, null, 3, 4), op("tick", null, null, 5, 6), op("read", null, 0, 7, 8)));
    }

    @Test
    void aCallThatThrewIsNotAskedForAnAcceptableResult() {
        assertEquals(Verdict.LINEARIZABLE, check(new TimeToLive(), op("write", 7, "meaningless", 1, NO_RESPONSE),
                op("read", null, 7, 2, 3)));
    }

    // --- latestWrite: caches and loaders

    private static final SequentialSpec<?> LATEST = SequentialSpec.latestWrite(key -> 0);

    @Test
    void aReadAfterAWriteMustSeeIt() {
        assertEquals(Verdict.LINEARIZABLE, check(LATEST, op("read", "k", 0, 1, 2),
                op("write", Map.entry("k", 1), null, 3, 4), op("read", "k", 1, 5, 6)));
        assertEquals(Verdict.NOT_LINEARIZABLE, check(LATEST,
                op("write", Map.entry("k", 1), null, 1, 2), op("read", "k", 0, 3, 4)));
    }

    @Test
    void aReadDuringAWriteMaySeeEitherValue() {
        for (int seen : new int[] {0, 1}) {
            assertEquals(Verdict.LINEARIZABLE, check(LATEST,
                    op("write", Map.entry("k", 1), null, 1, 4), op("read", "k", seen, 2, 3)));
        }
    }

    @Test
    void whatTheWriteItselfReturnsIsNotChecked() {
        assertEquals(Verdict.LINEARIZABLE, check(LATEST, op("write", Map.entry("k", 1), "the old value", 1, 2)));
    }

    @Test
    void eachKeyHasItsOwnValue() {
        assertEquals(Verdict.LINEARIZABLE, check(LATEST,
                op("write", Map.entry("a", 1), null, 1, 2), op("read", "b", 0, 3, 4)));
    }

    @Test
    void byKeyPutsAWriteAndAReadOfOneKeyTogether() {
        OperationHistory.Partition byKey = OperationHistory.Partition.byKey();
        assertEquals("k", byKey.keyOf("write", Map.entry("k", 1)));
        assertEquals("k", byKey.keyOf("read", "k"));
    }

    @Test
    void anUnknownOperationIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> check(LATEST, op("get", "k", 0, 1, 2)));
        assertTrue(e.getMessage().contains("get") && e.getMessage().contains("read"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> check(LATEST, op("write", "k", null, 1, 2)));
    }

    /** A source of values and a cache over it; a correct one forgets the cached value on a write. */
    private static final class ReadThrough {
        private final Map<String, Integer> source = new ConcurrentHashMap<>(Map.of("k", 0));
        private final Map<String, Integer> cache = new ConcurrentHashMap<>();
        private final boolean invalidates;

        ReadThrough(boolean invalidates) {
            this.invalidates = invalidates;
        }

        int read(String key) {
            return cache.computeIfAbsent(key, source::get);
        }

        void write(String key, int value) {
            source.put(key, value);
            if (invalidates) {
                cache.remove(key);
            }
        }
    }

    private static AsyncFindings readAroundAWrite(boolean invalidates) throws Throwable {
        OperationHistory<ReadThrough> history = OperationHistory.of(() -> new ReadThrough(invalidates))
                .verifiedAgainst(LATEST, OperationHistory.Partition.byKey());
        return run(() -> {
            ReadThrough cache = history.subject();
            history.call("read", "k", () -> cache.read("k"));
            AsyncTestContext.rendezvous();
            history.run("write", Map.entry("k", 1), () -> cache.write("k", 1));
            AsyncTestContext.rendezvous();
            history.call("read", "k", () -> cache.read("k"));
        });
    }

    @Test
    void aCacheThatKeepsTheOldValueIsReported() throws Throwable {
        assertNotLinearizable(readAroundAWrite(false));
    }

    @Test
    void aCacheThatForgetsItIsNot() throws Throwable {
        readAroundAWrite(true).assertNotReported("Linearizability");
    }

    /** A loader whose second caller joins the first caller's fetch, or fetches for itself. */
    private static final class Loader {
        private final boolean joinsAnOlderFetch;
        private volatile int source;
        private volatile int fetched;

        Loader(boolean joinsAnOlderFetch) {
            this.joinsAnOlderFetch = joinsAnOlderFetch;
        }

        int slowFetch() {
            int value = source;
            fetched = value;
            AsyncTestContext.rendezvous(); // the fetch has begun
            AsyncTestContext.rendezvous(); // the other worker has published and looked up
            return value;
        }

        int lookup() {
            return joinsAnOlderFetch ? fetched : source;
        }
    }

    private static AsyncFindings lookupBehindAnOlderFetch(boolean joins) throws Throwable {
        OperationHistory<Loader> history = OperationHistory.of(() -> new Loader(joins)).verifiedAgainst(LATEST);
        Map<Loader, AtomicInteger> roles = new ConcurrentHashMap<>();
        return run(() -> {
            Loader loader = history.subject();
            if (roles.computeIfAbsent(loader, l -> new AtomicInteger()).getAndIncrement() == 0) {
                history.call("read", "k", loader::slowFetch);
                return;
            }
            AsyncTestContext.rendezvous();
            history.run("write", Map.entry("k", 1), () -> loader.source = 1);
            history.call("read", "k", loader::lookup);
            AsyncTestContext.rendezvous();
        });
    }

    @Test
    void aWaiterThatTakesAFetchOlderThanItsRequestIsReported() throws Throwable {
        assertNotLinearizable(lookupBehindAnOlderFetch(true));
    }

    @Test
    void aWaiterThatFetchesForItselfIsNot() throws Throwable {
        lookupBehindAnOlderFetch(false).assertNotReported("Linearizability");
    }

    // --- loans: pools

    private static final Object A = new Object();
    private static final Object B = new Object();

    @Test
    void oneItemMayBeLentAgainOnceItIsBack() {
        assertEquals(Verdict.LINEARIZABLE, check(SequentialSpec.loans(1), op("borrow", null, A, 1, 2),
                op("giveBack", A, null, 3, 4), op("borrow", null, A, 5, 6)));
    }

    @Test
    void anItemLentTwiceIsReported() {
        assertEquals(Verdict.NOT_LINEARIZABLE, check(SequentialSpec.loans(2),
                op("borrow", null, A, 1, 3), op("borrow", null, A, 2, 4)));
    }

    @Test
    void moreItemsThanTheLimitAreReported() {
        Op[] two = {op("borrow", null, A, 1, 2), op("borrow", null, B, 3, 4)};
        assertEquals(Verdict.LINEARIZABLE, check(SequentialSpec.loans(2), two));
        assertEquals(Verdict.NOT_LINEARIZABLE, check(SequentialSpec.loans(1), two));
    }

    @Test
    void aBorrowThatOverlapsAReturnMayComeAfterIt() {
        assertEquals(Verdict.LINEARIZABLE, check(SequentialSpec.loans(1), op("borrow", null, A, 1, 2),
                op("giveBack", A, null, 3, 6), op("borrow", null, A, 4, 5)));
    }

    @Test
    void aBorrowThatGotNothingOrThrewLendsNothing() {
        assertEquals(Verdict.LINEARIZABLE, check(SequentialSpec.loans(1), op("borrow", null, null, 1, 2),
                op("borrow", null, null, 3, NO_RESPONSE), op("borrow", null, A, 5, 6)));
    }

    @Test
    void itemsAreToldApartByIdentity() {
        assertEquals(Verdict.LINEARIZABLE, check(SequentialSpec.loans(2),
                op("borrow", null, new ArrayList<>(), 1, 2), op("borrow", null, new ArrayList<>(), 3, 4)));
    }

    @Test
    void anItemGivenBackTwiceIsReported() {
        assertEquals(Verdict.NOT_LINEARIZABLE, check(SequentialSpec.loans(1), op("borrow", null, A, 1, 2),
                op("giveBack", A, null, 3, 4), op("giveBack", A, null, 5, 6)));
    }

    @Test
    void aLimitBelowOneAndAnUnknownOperationAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> SequentialSpec.loans(0));
        assertThrows(IllegalArgumentException.class,
                () -> check(SequentialSpec.loans(1), op("take", null, A, 1, 2)));
    }

    /** A pool of two that takes an idle item in one step, or looks at it and then removes it. */
    private static final class Pool {
        private final Deque<Object> idle = new ArrayDeque<>(List.of(new Object(), new Object()));
        private final boolean atomic;

        Pool(boolean atomic) {
            this.atomic = atomic;
        }

        Object borrow() {
            if (atomic) {
                synchronized (idle) {
                    return idle.poll();
                }
            }
            Object item;
            synchronized (idle) {
                item = idle.peek();
            }
            AsyncTestContext.rendezvous(); // both workers have seen the same item
            synchronized (idle) {
                idle.remove(item);
            }
            return item;
        }

        void giveBack(Object item) {
            synchronized (idle) {
                idle.push(item);
            }
        }
    }

    private static AsyncFindings borrowAndGiveBack(boolean atomic) throws Throwable {
        OperationHistory<Pool> history =
                OperationHistory.of(() -> new Pool(atomic)).verifiedAgainst(SequentialSpec.loans(2));
        return run(() -> {
            Pool pool = history.subject();
            for (int i = 0; i < 3; i++) {
                Object item = history.call("borrow", null, pool::borrow);
                AsyncTestContext.rendezvous();
                history.run("giveBack", item, () -> pool.giveBack(item));
                AsyncTestContext.rendezvous();
            }
        });
    }

    @Test
    void aPoolThatLendsOneItemTwiceIsReported() throws Throwable {
        assertNotLinearizable(borrowAndGiveBack(false));
    }

    @Test
    void aPoolThatTakesItInOneStepIsNot() throws Throwable {
        borrowAndGiveBack(true).assertNotReported("Linearizability");
    }

    // --- winners: one winner per key (#1940)

    private static final SequentialSpec<?> ONE_WINNER = SequentialSpec.winners(1);

    @Test
    void twoClaimsOfOneKeyBothWonAreReported() {
        assertEquals(Verdict.NOT_LINEARIZABLE, check(ONE_WINNER,
                op("claim", "k", true, 1, 3), op("claim", "k", true, 2, 4)));
        assertEquals(Verdict.LINEARIZABLE, check(ONE_WINNER,
                op("claim", "k", true, 1, 3), op("claim", "k", false, 2, 4)));
    }

    @Test
    void aReleaseLetsTheNextClaimWin() {
        assertEquals(Verdict.LINEARIZABLE, check(ONE_WINNER, op("claim", "k", true, 1, 2),
                op("release", "k", null, 3, 4), op("claim", "k", true, 5, 6)));
        assertEquals(Verdict.NOT_LINEARIZABLE, check(ONE_WINNER, op("release", "k", null, 1, 2)));
    }

    @Test
    void eachKeyHasItsOwnWinnersAndALimitAboveOneIsKept() {
        assertEquals(Verdict.LINEARIZABLE, check(ONE_WINNER,
                op("claim", "a", true, 1, 2), op("claim", "b", true, 3, 4)));
        SequentialSpec<?> two = SequentialSpec.winners(2);
        assertEquals(Verdict.LINEARIZABLE, check(two,
                op("claim", "k", true, 1, 4), op("claim", "k", true, 2, 5)));
        assertEquals(Verdict.NOT_LINEARIZABLE, check(two, op("claim", "k", true, 1, 4),
                op("claim", "k", true, 2, 5), op("claim", "k", true, 3, 6)));
    }

    @Test
    void aNewIdIsAWinAndNullIsALoss() {
        assertEquals(Verdict.NOT_LINEARIZABLE, check(ONE_WINNER,
                op("claim", "k", 41L, 1, 3), op("claim", "k", 42L, 2, 4)));
        assertEquals(Verdict.LINEARIZABLE, check(ONE_WINNER,
                op("claim", "k", 41L, 1, 3), op("claim", "k", null, 2, 4)));
    }

    @Test
    void aClaimThatThrewWonNothing() {
        assertEquals(Verdict.LINEARIZABLE, check(ONE_WINNER,
                op("claim", "k", "meaningless", 1, NO_RESPONSE), op("claim", "k", true, 2, 3)));
    }

    @Test
    void aLimitBelowOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> SequentialSpec.winners(0));
    }

    /** A claim on a map that checks, waits for its peer, then puts, or puts if absent in one step. */
    private static final class Claims {
        private final boolean atomic;
        private final Map<Object, Object> taken = new ConcurrentHashMap<>();

        Claims(boolean atomic) {
            this.atomic = atomic;
        }

        boolean claim(Object key) {
            if (atomic) {
                boolean won = taken.putIfAbsent(key, key) == null;
                AsyncTestContext.rendezvous();
                return won;
            }
            boolean free = !taken.containsKey(key);
            AsyncTestContext.rendezvous(); // both workers have looked
            if (free) {
                taken.put(key, key);
            }
            return free;
        }
    }

    private static AsyncFindings claimOneKey(boolean atomic) throws Throwable {
        OperationHistory<Claims> history =
                OperationHistory.of(() -> new Claims(atomic)).verifiedAgainst(SequentialSpec.winners(1));
        return run(() -> {
            Claims claims = history.subject();
            history.call("claim", "k", () -> claims.claim("k"));
        });
    }

    @Test
    void aCheckThenPutThatLetsTwoCallersWinIsReported() throws Throwable {
        assertNotLinearizable(claimOneKey(false));
    }

    @Test
    void aPutIfAbsentIsNot() throws Throwable {
        claimOneKey(true).assertNotReported("Linearizability");
    }

    // --- cleanLoans: what is lent is clean (#1941)

    private static final SequentialSpec<?> CLEAN = SequentialSpec.cleanLoans(2);

    private static SequentialSpec.Lent lent(Object item, boolean clean) {
        return new SequentialSpec.Lent(item, clean);
    }

    @Test
    void aDirtyLendIsReportedAndACleanOneIsNot() {
        Object item = new Object();
        assertEquals(Verdict.NOT_LINEARIZABLE, check(CLEAN, op("borrow", null, lent(item, false), 1, 2)));
        assertEquals(Verdict.LINEARIZABLE, check(CLEAN, op("borrow", null, lent(item, true), 1, 2),
                op("giveBack", item, null, 3, 4), op("borrow", null, lent(item, true), 5, 6)));
    }

    @Test
    void cleanLoansKeepsTheLoansRules() {
        Object item = new Object();
        assertEquals(Verdict.NOT_LINEARIZABLE, check(CLEAN,
                op("borrow", null, lent(item, true), 1, 2), op("borrow", null, lent(item, true), 3, 4)));
        assertEquals(Verdict.LINEARIZABLE, check(CLEAN, op("borrow", null, null, 1, 2),
                op("borrow", null, lent(null, false), 3, 4)));
    }

    @Test
    void aBorrowThatDoesNotSayWhetherItIsCleanIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> check(CLEAN,
                op("borrow", null, new Object(), 1, 2)));
        assertTrue(e.getMessage().contains("Lent"), e.getMessage());
    }

    /** A pool of one item that a borrower dirties; the clean one wipes it when it comes back. */
    private static final class DirtyingPool {
        private final boolean cleans;
        private final StringBuilder item = new StringBuilder();

        DirtyingPool(boolean cleans) {
            this.cleans = cleans;
        }

        synchronized StringBuilder borrow() {
            return item;
        }

        synchronized void giveBack(StringBuilder returned) {
            if (cleans) {
                returned.setLength(0);
            }
        }
    }

    private static AsyncFindings lendAfterUse(boolean cleans) throws Throwable {
        OperationHistory<DirtyingPool> history =
                OperationHistory.of(() -> new DirtyingPool(cleans)).verifiedAgainst(SequentialSpec.cleanLoans(1));
        Object turn = new Object();
        return run(() -> {
            DirtyingPool pool = history.subject();
            synchronized (turn) { // one borrower at a time: only the lend's state is under test
                SequentialSpec.Lent lend = history.call("borrow", null, () -> {
                    StringBuilder b = pool.borrow();
                    return lent(b, b.length() == 0);
                });
                StringBuilder item = (StringBuilder) Objects.requireNonNull(lend.item());
                item.append("left behind");
                history.run("giveBack", item, () -> pool.giveBack(item));
            }
        });
    }

    @Test
    void aPoolThatLendsWhatTheLastBorrowerLeftIsReported() throws Throwable {
        assertNotLinearizable(lendAfterUse(false));
    }

    @Test
    void aPoolThatCleansWhatComesBackIsNot() throws Throwable {
        lendAfterUse(true).assertNotReported("Linearizability");
    }
}
