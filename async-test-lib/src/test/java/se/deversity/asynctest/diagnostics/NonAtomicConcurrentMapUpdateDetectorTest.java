package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.junit.jupiter.api.Assertions.*;

class NonAtomicConcurrentMapUpdateDetectorTest {

    @Test
    void cleanWhenNoAccess() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void singleThreadCheckThenActIsNotFlagged() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        for (int i = 0; i < 5; i++) {
            d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread());
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void sameMapAndKeyAcrossThreadsIsFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, "user-1", "cache-fill", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(map, "user-1", "cache-fill", Thread.currentThread()));
        t.start();
        t.join();
        var report = d.analyze();
        assertTrue(report.hasIssues());
        String msg = report.violations.get(0);
        assertTrue(msg.contains("cache-fill"));
        assertTrue(msg.contains("user-1"));
        assertTrue(msg.contains("2 threads"));
        assertTrue(msg.contains("putIfAbsent"));
        assertEquals(1, report.structuredViolations.size());
        assertEquals("NonAtomicConcurrentMapUpdate", report.structuredViolations.get(0).detector());
        assertEquals(2, report.structuredViolations.get(0).attributes().get("threadCount"));
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
    }

    @Test
    void aFindingNamesWhereTheMapWasFirstUsed() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, "user-1", "cache-fill", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(map, "user-1", "cache-fill", Thread.currentThread()));
        t.start();
        t.join();

        String msg = d.analyze().violations.get(0);

        assertTrue(msg.contains("first used at") && msg.contains("NonAtomicConcurrentMapUpdateDetectorTest"),
                "a reader has to be able to find which map this is (#1993): " + msg);
    }

    @Test
    void differentKeysOnSameMapAreTrackedSeparately() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, "a", "op", Thread.currentThread());
        d.recordCheckThenAct(map, "b", "op", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(map, "a", "op", Thread.currentThread()));
        t.start();
        t.join();
        var report = d.analyze();
        // only key "a" was touched by two threads
        assertEquals(1, report.violations.size());
        assertTrue(report.violations.get(0).contains("'a'"));
    }

    @Test
    void differentMapsAreTrackedSeparately() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> m1 = new ConcurrentHashMap<>();
        ConcurrentMap<String, String> m2 = new ConcurrentHashMap<>();
        d.recordCheckThenAct(m1, "k", "op", Thread.currentThread());
        d.recordCheckThenAct(m2, "k", "op", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(m1, "k", "op", Thread.currentThread()));
        t.start();
        t.join();
        var report = d.analyze();
        assertEquals(1, report.violations.size());
    }

    @Test
    void checkThenActUnderTheMapsOwnMonitorIsNotFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        Runnable fillOnce = () -> {
            synchronized (map) {
                if (!map.containsKey("k")) {
                    map.put("k", "v");
                }
                d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread());
            }
        };
        onTwoThreads(fillOnce);

        assertFalse(d.analyze().hasIssues(),
                "every check-then-act on the key held one lock, so no second caller could land "
                        + "between the check and the put; reporting it as a lost update at HIGH "
                        + "is a false positive: " + d.analyze());
    }

    @Test
    void checkThenActUnderADeclaredPrivateLockIsNotFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        Object lock = new Object();
        Runnable fillOnce = () -> {
            try (var held = se.deversity.asynctest.AsyncTestContext.holdingLock(lock)) {
                synchronized (lock) {
                    if (!map.containsKey("k")) {
                        map.put("k", "v");
                    }
                    d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread());
                }
            }
        };
        onTwoThreads(fillOnce);

        assertFalse(d.analyze().hasIssues(), "one declared lock covered both callers");
    }

    @Test
    void checkThenActUnderTwoDifferentLocksIsStillFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        Object first = new Object();
        Object second = new Object();
        Thread a = new Thread(() -> fillUnder(d, map, first));
        Thread b = new Thread(() -> fillUnder(d, map, second));
        a.start();
        a.join();
        b.start();
        b.join();

        assertTrue(d.analyze().hasIssues(),
                "each caller held a lock, but not the same one, so they never excluded each other");
    }

    @Test
    void distinctKeysWithTheSameStringFormAreTrackedSeparately() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<Object, String> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, 1, "op", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(map, "1", "op", Thread.currentThread()));
        t.start();
        t.join();

        assertFalse(d.analyze().hasIssues(),
                "Integer 1 and String \"1\" are two keys of the map, so each was reached by one "
                        + "thread; merging them by their string form invented a shared site");
    }

    /**
     * The verdict-evidence-corpus argues this detector's VERDICT from its lockset and its
     * happens-before model (#818): a check-then-act ordered after another thread's cannot land
     * between that thread's check and its put. Both halves hand over through the same latch; only
     * the declared edge differs.
     */
    @Test
    void checkThenActOrderedAfterAnotherThreadsIsNotFlagged() throws Exception {
        assertFalse(handedOver(true).analyze().hasIssues(),
                "the second caller's check-then-act happens after the first one's, so no update "
                        + "can be lost between them");
    }

    @Test
    void theSameHandOverWithoutTheEdgeIsStillFlagged() throws Exception {
        assertTrue(handedOver(false).analyze().hasIssues(),
                "with no edge the model cannot order the two callers, so the lockset decides, "
                        + "and no lock covered either");
    }

    /**
     * #827: {@code if (!map.containsKey(k)) map.put(k, CONSTANT)} on two threads puts one
     * instance twice, so the map ends as it would under {@code putIfAbsent} and no caller holds a
     * value the map dropped.
     */
    @Test
    void callersThatAllPutTheSameInstanceAreNotFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Boolean> map = new ConcurrentHashMap<>();
        onTwoThreads(() -> {
            if (!map.containsKey("k")) {
                map.put("k", Boolean.TRUE);
            }
            d.recordCheckThenAct(map, "k", Boolean.TRUE, "mark-seen", Thread.currentThread());
        });

        assertFalse(d.analyze().hasIssues(),
                "both callers put the same instance, so whichever put landed last, nothing was "
                        + "lost: " + d.analyze());
    }

    @Test
    void callersPuttingDifferentValuesAreStillFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        onTwoThreads(() -> {
            String session = "session-" + Thread.currentThread().threadId();
            if (!map.containsKey("k")) {
                map.put("k", session);
            }
            d.recordCheckThenAct(map, "k", session, "get-or-create", Thread.currentThread());
        });

        var report = d.analyze();
        assertTrue(report.hasIssues(), "each caller put its own session, so one overwrote the other");
        assertEquals(1, report.structuredViolations.size());
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
    }

    /**
     * The catalog's buggy example: two empty lists are equal, but each caller adds to the one it
     * put, and the list the map dropped takes that caller's element with it. Equality would have
     * excused the lost element, so values are compared by identity.
     */
    @Test
    void equalButDistinctValuesAreStillFlagged() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, List<String>> map = new ConcurrentHashMap<>();
        onTwoThreads(() -> {
            List<String> fresh = new ArrayList<>();
            if (!map.containsKey("k")) {
                map.put("k", fresh);
            }
            d.recordCheckThenAct(map, "k", fresh, "add-to-bucket", Thread.currentThread());
        });

        assertTrue(d.analyze().hasIssues(),
                "two new empty lists are equal and still two instances; the one the map dropped "
                        + "loses what its caller adds to it");
    }

    @Test
    void aCallerThatRecordedNoValueKeepsTheFinding() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Boolean> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, "k", Boolean.TRUE, "mark-seen", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(map, "k", "mark-seen", Thread.currentThread()));
        t.start();
        t.join();

        assertTrue(d.analyze().hasIssues(),
                "the second caller did not say what it put, so the pair cannot be shown to agree");
    }

    @Test
    void theOverloadWithoutAValueStillFlagsASameValuePair() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Boolean> map = new ConcurrentHashMap<>();
        onTwoThreads(() -> {
            if (!map.containsKey("k")) {
                map.put("k", Boolean.TRUE);
            }
            d.recordCheckThenAct(map, "k", "mark-seen", Thread.currentThread());
        });

        assertTrue(d.analyze().hasIssues(),
                "without the value the detector cannot tell a same-value pair from a lost update");
    }

    /**
     * #833: the same-instance excuse is judged per round, as the sharing verdict is. Rounds run
     * one after another, so callers of different rounds never overlapped: a round whose callers
     * all put that round's instance lost nothing, whatever another round put.
     */
    @Test
    void callersThatAgreeWithinEachRoundAreNotFlaggedForPuttingAnotherInstanceNextRound()
            throws Exception {
        var scope = new SelfGuard.Scope();
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        for (int round = 0; round < 3; round++) {
            Object token = new Object();
            onTwoThreadsIn(scope, () -> d.recordCheckThenAct(
                    map, "k", token, "install-token", Thread.currentThread()));
            scope.markInvocationStart();
        }

        assertFalse(d.analyze().hasIssues(),
                "every round's two callers put that round's one token, so no round lost a put; "
                        + "the tokens of different rounds never met: " + d.analyze());
    }

    @Test
    void aRoundWhoseCallersPutDifferentInstancesStillFires() throws Exception {
        var scope = new SelfGuard.Scope();
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        Object token = new Object();
        onTwoThreadsIn(scope, () -> d.recordCheckThenAct(
                map, "k", token, "install-token", Thread.currentThread()));
        scope.markInvocationStart();
        onTwoThreadsIn(scope, () -> d.recordCheckThenAct(
                map, "k", new Object(), "install-token", Thread.currentThread()));
        scope.markInvocationStart();
        onTwoThreadsIn(scope, () -> d.recordCheckThenAct(
                map, "k", token, "install-token", Thread.currentThread()));

        var report = d.analyze();
        assertTrue(report.hasIssues(),
                "the second round's callers each put their own instance, so one put was lost there");
        assertEquals(1, report.structuredViolations.size());
        assertEquals(2, report.structuredViolations.get(0).attributes().get("threadCount"),
                "the report counts the threads of the round that lost a put");
    }

    /**
     * A round that disagreed but had one caller raced nobody, and a round that raced agreed, so
     * no round lost a put. Judged over the run, the two made a finding together.
     */
    @Test
    void aDisagreementWithNoRaceDoesNotConvictARoundThatRacedInAgreement() throws Exception {
        var scope = new SelfGuard.Scope();
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        Object token = new Object();
        onTwoThreadsIn(scope, () -> d.recordCheckThenAct(
                map, "k", token, "install-token", Thread.currentThread()));
        scope.markInvocationStart();
        inOneThreadIn(scope, () -> {
            d.recordCheckThenAct(map, "k", new Object(), "install-token", Thread.currentThread());
            d.recordCheckThenAct(map, "k", "install-token", Thread.currentThread());
        });

        assertFalse(d.analyze().hasIssues(),
                "the round with two callers agreed, and the round that did not had one caller: "
                        + d.analyze());
    }

    private static NonAtomicConcurrentMapUpdateDetector handedOver(boolean declared) throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        var latch = new java.util.concurrent.CountDownLatch(1);
        Thread first = new Thread(() -> {
            d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread());
            map.putIfAbsent("k", "v");
            if (declared) {
                HappensBefore.release(latch);
            }
            latch.countDown();
        });
        Thread second = new Thread(() -> {
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (declared) {
                HappensBefore.acquire(latch);
            }
            d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread());
        });
        second.start();
        first.start();
        first.join();
        second.join();
        return d;
    }

    private static void fillUnder(NonAtomicConcurrentMapUpdateDetector d,
                                  ConcurrentMap<String, String> map, Object lock) {
        try (var held = se.deversity.asynctest.AsyncTestContext.holdingLock(lock)) {
            synchronized (lock) {
                map.putIfAbsent("k", "v");
                d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread());
            }
        }
    }

    private static void onTwoThreads(Runnable body) throws InterruptedException {
        Thread a = new Thread(body);
        Thread b = new Thread(body);
        a.start();
        b.start();
        a.join();
        b.join();
    }

    private static void onTwoThreadsIn(SelfGuard.Scope scope, Runnable body) throws InterruptedException {
        onTwoThreads(boundTo(scope, body));
    }

    private static void inOneThreadIn(SelfGuard.Scope scope, Runnable body) throws InterruptedException {
        Thread t = new Thread(boundTo(scope, body));
        t.start();
        t.join();
    }

    /** Runs {@code body} with {@code scope} bound, as a runner worker has its run's round clock. */
    private static Runnable boundTo(SelfGuard.Scope scope, Runnable body) {
        return () -> {
            SelfGuard.Scope.bind(scope);
            try {
                body.run();
            } finally {
                SelfGuard.Scope.unbind();
            }
        };
    }

    @Test
    void nullsAreIgnored() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        d.recordCheckThenAct(null, "k", "op", Thread.currentThread());
        d.recordCheckThenAct(new ConcurrentHashMap<>(), "k", "op", null);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void nullKeyIsHandled() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, null, "op", Thread.currentThread());
        Thread t = new Thread(() -> d.recordCheckThenAct(map, null, "op", Thread.currentThread()));
        t.start();
        t.join();
        assertTrue(d.analyze().hasIssues());
    }

    /** Each of two threads runs {@code body} once, one after the other, in the same round. */
    private static void byTwoThreads(Runnable body) throws InterruptedException {
        for (int i = 0; i < 2; i++) {
            Thread t = new Thread(body);
            t.start();
            t.join();
        }
    }

    private static TrustTier tierOf(NonAtomicConcurrentMapUpdateDetector.Report report) {
        assertEquals(1, report.grades().size(), report.toString());
        return report.grades().get(0).tier();
    }

    @Test
    void aWovenFillOnAMissIsAPromptNotAVerdict() throws Exception {
        // V v = cache.get(k); if (v == null) { v = compute(k); cache.put(k, v); } (#1604): both
        // callers found the key absent, so the race costs a second computation of an equal value,
        // or, where the check decides other work, that work twice. The agent cannot tell which.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> cache = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            d.agentCheck(cache, "expr", true, true);
            d.agentAct(cache, "expr", new String("parsed:expr"), false);
        });
        var report = d.analyze();
        assertTrue(report.hasIssues(), "the race is still reported");
        assertEquals(TrustTier.PROMPT, tierOf(report), report.toString());
        assertTrue(report.violations.get(0).contains("found the key absent and each putting an equal value"),
                report.violations.get(0));
    }

    @Test
    void aWovenFindingNamesWhereTheCheckAndTheActRan() throws Exception {
        // Neo4j's maps read as "get-then-remove on ConcurrentHashMap@2" with nothing to find
        // them by (#1993): the put or remove site is the first use, and the check is its own line.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> sessions = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            checkTheSession(d, sessions);
            dropTheSession(d, sessions);
        });

        String msg = d.analyze().violations.get(0);

        assertTrue(msg.contains("dropTheSession"), "the act's line: " + msg);
        assertTrue(msg.contains("checked at") && msg.contains("checkTheSession"),
                "the check's line, so both halves of the pair can be found: " + msg);
    }

    private static void checkTheSession(NonAtomicConcurrentMapUpdateDetector d,
                                        ConcurrentMap<String, String> sessions) {
        d.agentCheck(sessions, "user-1", false, true);
    }

    private static void dropTheSession(NonAtomicConcurrentMapUpdateDetector d,
                                       ConcurrentMap<String, String> sessions) {
        d.agentAct(sessions, "user-1", null, true);
    }

    @Test
    void aWovenContainsKeyMissFillIsAPromptToo() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<Class<?>, Boolean> cache = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            d.agentCheck(cache, String.class, true, false);
            d.agentAct(cache, String.class, Boolean.TRUE, false);
        });
        assertEquals(TrustTier.PROMPT, tierOf(d.analyze()));
    }

    @Test
    void aWovenMissFillOfUnequalValuesStaysAVerdict() throws Exception {
        // Each caller found the key absent and put its own new object: each keeps a different
        // instance for one key, two sessions for one user, which is the lost update itself.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> sessions = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            d.agentCheck(sessions, "user-1", true, true);
            d.agentAct(sessions, "user-1", new Object(), false);
        });
        var report = d.analyze();
        assertEquals(TrustTier.VERDICT, tierOf(report));
        assertTrue(report.violations.get(0).contains("lose updates"), report.violations.get(0));
    }

    @Test
    void aWovenReadModifyWriteStaysAVerdict() throws Exception {
        // v = map.get(k); map.put(k, v + 1): both read a value and wrote back one derived from it.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Integer> counts = new ConcurrentHashMap<>(java.util.Map.of("k", 1));
        byTwoThreads(() -> {
            d.agentCheck(counts, "k", false, true);
            d.agentAct(counts, "k", 2, false);
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    @Test
    void aRoundMixingAMissFillAndAReadModifyWriteStaysAVerdict() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Integer> counts = new ConcurrentHashMap<>();
        boolean[] first = {true};
        byTwoThreads(() -> {
            boolean miss = first[0];
            first[0] = false;
            d.agentCheck(counts, "k", miss, true);
            d.agentAct(counts, "k", miss ? 1 : 2, false);
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    @Test
    void aHandRecordedCheckThenActStaysAVerdict() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        byTwoThreads(() -> d.recordCheckThenAct(map, "k", "lazy-fill", Thread.currentThread()));
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    /** A value whose equals throws: two fills of it cannot be shown equal. */
    static final class Unequal {
        @Override public boolean equals(Object other) { throw new IllegalStateException("no equality"); }
        @Override public int hashCode() { return 1; }
    }

    @Test
    void aFillWhoseEqualsThrowsStaysAVerdict() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> cache = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            d.agentCheck(cache, "k", true, true);
            d.agentAct(cache, "k", new Unequal(), false);
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    @Test
    void aFillAfterTheValuesDifferedStaysAVerdict() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> cache = new ConcurrentHashMap<>();
        String[] values = {"a", "b", "a"};
        int[] next = {0};
        for (int i = 0; i < 3; i++) {
            String value = values[next[0]++];
            Thread t = new Thread(() -> {
                d.agentCheck(cache, "k", true, true);
                d.agentAct(cache, "k", value, false);
            });
            t.start();
            t.join();
        }
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()), "once two fills differ the round stays unequal");
    }

    @Test
    void aFillOfNullStaysAVerdict() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Map<String, String> cache = java.util.Collections.synchronizedMap(new java.util.HashMap<>());
        byTwoThreads(() -> {
            d.agentCheck(cache, "k", true, true);
            d.agentAct(cache, "k", null, false);
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()), "a null put says nothing about equality");
    }

    @Test
    void aRemoveAfterAMissIsNotAFill() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> cache = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            d.agentCheck(cache, "k", true, true);
            d.agentAct(cache, "k", null, true);
        });
        var report = d.analyze();
        assertEquals(TrustTier.VERDICT, tierOf(report), report.toString());
        assertTrue(report.violations.get(0).contains("get-then-remove"), report.violations.get(0));
    }

    @Test
    void aMissFollowedByARefusedPutIfAbsentIsAPromptNamingTheLosers() throws Exception {
        // #2008: a thread that found the key absent built a value, and another thread's
        // putIfAbsent won; the loser's value was built for nothing.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        Object winner = new Object();
        Runnable loser = () -> {
            d.agentCheck(map, "bean", true, true);
            d.agentPutIfAbsent(map, "bean", new Object(), winner);
        };
        loser.run();
        Thread other = new Thread(loser, "second-loser");
        other.start();
        other.join();

        var report = d.analyze();
        assertEquals(1, report.violations.size(), report.toString());
        String msg = report.violations.get(0);
        assertTrue(msg.contains("get-then-putIfAbsent") && msg.contains("for key(s) 'bean'"), msg);
        assertTrue(msg.contains("2 time(s)") && msg.contains("second-loser"), msg);
        assertTrue(msg.contains("computeIfAbsent"), msg);
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList(),
                "a cache of a cheap, pure value only builds it twice: whether a loser's build "
                        + "mattered is what the agent cannot see");
        assertEquals(DetectorTrust.Evidence.HEURISTIC, report.grades().get(0).evidence());
        assertEquals(IssueSeverity.MEDIUM, report.structuredViolations.get(0).severity());
        assertEquals(2, report.structuredViolations.get(0).attributes().get("lostBuilds"));
    }

    @Test
    void aRefusedPutIfAbsentWithoutAMissOnThatKeyIsNotALostBuild() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        ConcurrentMap<String, Object> other = new ConcurrentHashMap<>();
        Object winner = new Object();
        d.agentCheck(map, "bean", false, true); // found it: nothing was built
        d.agentPutIfAbsent(map, "bean", new Object(), winner);
        d.agentCheck(map, "other", true, true); // a miss on another key
        d.agentPutIfAbsent(map, "bean", new Object(), winner);
        d.agentCheck(other, "bean", true, true); // a miss on another map
        d.agentPutIfAbsent(map, "bean", new Object(), winner);
        assertFalse(d.analyze().hasIssues(), d.analyze().toString());
    }

    @Test
    void oneMissIsConsumedByTheFirstPutIfAbsent() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        Object winner = new Object();
        d.agentCheck(map, "bean", true, false); // containsKey found it absent
        d.agentPutIfAbsent(map, "bean", new Object(), winner);
        d.agentPutIfAbsent(map, "bean", new Object(), winner); // no second miss before this one
        var report = d.analyze();
        assertEquals(1, report.violations.size(), report.toString());
        assertTrue(report.violations.get(0).contains("containsKey-then-putIfAbsent")
                && report.violations.get(0).contains("1 time(s)"), report.violations.toString());
    }

    @Test
    void aStoredPutIfAbsentConsumesTheMissToo() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        Object mine = new Object();
        d.agentCheck(map, "bean", true, true);
        d.agentPutIfAbsent(map, "bean", mine, null); // stored
        d.agentPutIfAbsent(map, "bean", new Object(), mine); // refused by its own entry
        assertFalse(d.analyze().hasIssues(), d.analyze().toString());
    }

    @Test
    void manyKeysOnOneMapAreOneFinding() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> map = new ConcurrentHashMap<>();
        for (int i = 0; i < 8; i++) {
            d.agentCheck(map, "k" + i, true, true);
            d.agentPutIfAbsent(map, "k" + i, new Object(), new Object());
        }
        var report = d.analyze();
        assertEquals(1, report.violations.size(), report.toString());
        assertTrue(report.violations.get(0).contains("8 time(s)")
                && report.violations.get(0).contains("and others"), report.violations.toString());
    }

    // ---- #1955: a member lost when another thread unlinks the live collection holding it ----

    /** Runs {@code body} on a thread named {@code name} and waits for it, failures propagated. */
    private static void on(String name, Runnable body) throws InterruptedException {
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        }, name);
        t.start();
        t.join();
        assertNull(failure.get(), () -> name + " failed: " + failure.get());
    }

    /** A room map holding one live set under "lobby", read once by the calling thread. */
    private static java.util.Set<String> room(NonAtomicConcurrentMapUpdateDetector d,
                                              ConcurrentHashMap<String, java.util.Set<String>> rooms) {
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        rooms.put("lobby", set);
        return set;
    }

    /** netty-socketio's join: get the set, add, and read the set back to check it is still mapped. */
    private static void join(NonAtomicConcurrentMapUpdateDetector d,
                             ConcurrentHashMap<String, java.util.Set<String>> rooms, String member,
                             Runnable betweenAddAndRecheck) {
        java.util.Set<String> set = rooms.get("lobby");
        d.agentValueSeen(rooms, "lobby", set);
        d.agentElementAdding(set, member);
        set.add(member);
        betweenAddAndRecheck.run();
        java.util.Set<String> again = rooms.get("lobby");
        d.agentValueSeen(rooms, "lobby", again);
    }

    /** The leave's unlink of the set, as the woven remove(key, value) reports it after it succeeded. */
    private static void unlink(NonAtomicConcurrentMapUpdateDetector d,
                               ConcurrentHashMap<String, java.util.Set<String>> rooms, java.util.Set<String> set) {
        assertTrue(rooms.remove("lobby", java.util.Collections.emptySet()) || rooms.remove("lobby", set));
        d.agentValueUnlinked(rooms, "lobby", set, java.util.Collections.emptySet());
    }

    @Test
    void aMemberWhoseAdderReadTheSetBackBeforeTheUnlinkIsLost() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        java.util.Set<String> set = room(d, rooms);
        on("joiner", () -> join(d, rooms, "j", () -> { }));
        on("leaver", () -> unlink(d, rooms, set)); // passed its emptiness check before the add
        var report = d.analyze();
        assertTrue(report.hasIssues(), "j was added and confirmed, then its set left the map");
        String text = report.toString();
        assertTrue(text.contains("'lobby'") && text.contains("'joiner'") && text.contains("'leaver'"), text);
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList());
    }

    @Test
    void aJoinThatRereadsAfterTheUnlinkRetriesAndIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        java.util.Set<String> set = room(d, rooms);
        on("joiner", () -> join(d, rooms, "j", () -> {
            try {
                on("leaver", () -> unlink(d, rooms, set));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }));
        assertFalse(d.analyze().hasIssues(), "the recheck found the set gone, so the join retries");
    }

    @Test
    void aMemberThatLeftBeforeTheUnlinkIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        java.util.Set<String> set = room(d, rooms);
        on("joiner", () -> {
            join(d, rooms, "j", () -> { });
            set.remove("j");
        });
        on("leaver", () -> unlink(d, rooms, set));
        assertFalse(d.analyze().hasIssues(), "the set was empty when it left the map");
    }

    @Test
    void anUnlinkComparedWithTheLiveCollectionItselfDiscardsOnPurposeAndIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        java.util.Set<String> set = room(d, rooms);
        on("joiner", () -> join(d, rooms, "j", () -> { }));
        on("closer", () -> {
            assertTrue(rooms.remove("lobby", set));
            d.agentValueUnlinked(rooms, "lobby", set, set);
        });
        assertFalse(d.analyze().hasIssues(), "the remover expected every member it unlinked");
    }

    @Test
    void aReAddThatLandsWhileTheUnlinkIsJudgedIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        var judging = new java.util.concurrent.CountDownLatch(1);
        var reAdded = new java.util.concurrent.CountDownLatch(1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        // The first time the judge asks whether the set holds a member, the joiner re-adds it.
        java.util.Set<String> set = new java.util.concurrent.CopyOnWriteArraySet<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean contains(Object o) {
                if (armed.compareAndSet(true, false)) {
                    judging.countDown();
                    awaitLatch(reAdded);
                }
                return super.contains(o);
            }

            @Override
            public boolean equals(Object o) {
                return super.equals(o);
            }

            @Override
            public int hashCode() {
                return super.hashCode();
            }
        };
        rooms.put("lobby", set);
        var rejoined = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread joiner = new Thread(() -> {
            try {
                join(d, rooms, "j", () -> { });                       // confirmed
                set.remove("j");                                       // left
                d.agentValueSeen(rooms, "lobby", rooms.get("lobby")); // rejoins: its last read
                rejoined.countDown();
                awaitLatch(judging);
                d.agentElementAdding(set, "j");                        // numbered, then stored
                set.add("j");
                reAdded.countDown();
            } catch (Throwable e) {
                failure.set(e);
            }
        }, "joiner");
        joiner.start();
        awaitLatch(rejoined);
        on("leaver", () -> {
            assertTrue(rooms.remove("lobby", java.util.Collections.emptySet()));
            armed.set(true);
            d.agentValueUnlinked(rooms, "lobby", set, java.util.Collections.emptySet());
        });
        joiner.join();
        assertNull(failure.get(), () -> "joiner failed: " + failure.get());
        assertTrue(set.contains("j"), "the re-add went into the unlinked set");
        var report = d.analyze();
        assertFalse(report.hasIssues(), () -> "the re-add came after the joiner's last read of the set: " + report);
    }

    private static void awaitLatch(java.util.concurrent.CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS), "the other thread never arrived");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aCollectionNeverReadThroughAConcurrentMapIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        java.util.Set<String> set = room(d, rooms);
        on("joiner", () -> {
            d.agentElementAdding(set, "j");
            set.add("j");
        });
        on("leaver", () -> unlink(d, rooms, set));
        assertFalse(d.analyze().hasIssues(), "no thread confirmed the set was mapped after adding");
    }
}
