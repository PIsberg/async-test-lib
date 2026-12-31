package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    void aWovenMissFillOfFreshInstancesIsAPrompt() throws Exception {
        // #1693: Avro's RecordReader, Ebean's CQueryPlan, CXF's URITemplate. Each caller found the
        // key absent and put its own new object, one whose class has no equals of its own, so
        // "unequal" says nothing about the values: a cache built one twice and kept the last.
        // A caller that keeps using the instance it put holds one the map dropped, which the
        // agent cannot see, so the race is a prompt, not a verdict.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> plans = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            d.agentCheck(plans, "select-1", true, true);
            d.agentAct(plans, "select-1", new Plan(), false);
        });
        var report = d.analyze();
        assertEquals(TrustTier.PROMPT, tierOf(report), report.toString());
        assertTrue(report.violations.get(0).contains("each putting its own new instance"),
                report.violations.get(0));
    }

    @Test
    void aWovenMissFillOfUnequalValuesStaysAVerdict() throws Exception {
        // Values with an equality of their own that differ: two callers computed different
        // values for one key (two session tokens for one user), and one of them is lost.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, String> sessions = new ConcurrentHashMap<>();
        int[] next = {0};
        byTwoThreads(() -> {
            String token = "token-" + next[0]++;
            d.agentCheck(sessions, "user-1", true, true);
            d.agentAct(sessions, "user-1", token, false);
        });
        var report = d.analyze();
        assertEquals(TrustTier.VERDICT, tierOf(report), report.toString());
        assertTrue(report.violations.get(0).contains("lose updates"), report.violations.get(0));
    }

    /** A built object compared by identity, as Ebean's CQueryPlan is. */
    static final class Plan { }

    @Test
    void aWovenMissFillOfAPerKeyLockStaysAVerdict() throws Exception {
        // if (locks.get(k) == null) locks.put(k, new ReentrantLock()), then lock it: two racers each
        // hold their own lock and exclude nobody. A bare Object put there is a monitor the same way.
        for (java.util.function.Supplier<Object> lock : List.<java.util.function.Supplier<Object>>of(
                java.util.concurrent.locks.ReentrantLock::new, Object::new,
                java.util.concurrent.CompletableFuture::new, StringBuilder::new)) {
            var d = new NonAtomicConcurrentMapUpdateDetector();
            ConcurrentMap<String, Object> locks = new ConcurrentHashMap<>();
            byTwoThreads(() -> {
                d.agentCheck(locks, "k", true, true);
                d.agentAct(locks, "k", lock.get(), false);
            });
            assertEquals(TrustTier.VERDICT, tierOf(d.analyze()), lock.get().getClass().getName());
        }
    }

    @Test
    void aWovenMissFillOfListsThatDifferByTheirElementsStaysAVerdict() throws Exception {
        // roles.put(user, List.of(myRole)) on a miss: ["admin"] and ["guest"] are two values.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, List<String>> roles = new ConcurrentHashMap<>();
        String[] role = {"admin", "guest"};
        int[] next = {0};
        byTwoThreads(() -> {
            List<String> mine = List.of(role[next[0]++]);
            d.agentCheck(roles, "user-1", true, true);
            d.agentAct(roles, "user-1", mine, false);
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    @Test
    void aWovenMissFillOfArraysIsJudgedByContent() throws Exception {
        // Two different session keys are two values; two equal ones are a recomputation.
        byte[][][] puts = {{{1}, {2}}, {{1}, {1}}};
        TrustTier[] expected = {TrustTier.VERDICT, TrustTier.PROMPT};
        for (int i = 0; i < puts.length; i++) {
            byte[][] keys = puts[i];
            var d = new NonAtomicConcurrentMapUpdateDetector();
            ConcurrentMap<String, byte[]> sessions = new ConcurrentHashMap<>();
            int[] next = {0};
            byTwoThreads(() -> {
                byte[] key = keys[next[0]++].clone();
                d.agentCheck(sessions, "user-1", true, true);
                d.agentAct(sessions, "user-1", key, false);
            });
            assertEquals(expected[i], tierOf(d.analyze()), "case " + i);
        }
    }

    @Test
    void moreCollectionFillsThanItFollowsKeepTheVerdict() throws Exception {
        // Past MAX_SIZED_FILLS a fill it cannot follow could be the one its caller went on to change.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, List<Plan>> calls = new ConcurrentHashMap<>();
        for (int i = 0; i <= NonAtomicConcurrentMapUpdateDetector.MAX_SIZED_FILLS; i++) {
            Thread th = new Thread(() -> {
                d.agentCheck(calls, "update", true, true);
                d.agentAct(calls, "update", new java.util.ArrayList<>(List.of(new Plan())), false);
            });
            th.start();
            th.join();
        }
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    /** Named only in a public signature, so reflecting on {@link NeedsDep} has to resolve it. */
    public static final class Dep { }

    /** A value class whose public method names a dependency its class loader cannot find. */
    public static final class NeedsDep {
        public void use(Dep dep) {
            assertNotNull(dep);
        }
    }

    @Test
    void aValueWhoseClassNamesAMissingDependencyNeverFailsThePut() throws Exception {
        // Class.getMethod resolves every public signature, so it throws NoClassDefFoundError for a
        // class whose optional dependency is absent; the woven put that called in must not fail.
        String name = NeedsDep.class.getName();
        byte[] bytes;
        try (var in = NeedsDep.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
            bytes = java.util.Objects.requireNonNull(in).readAllBytes();
        }
        ClassLoader hiding = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String className) throws ClassNotFoundException {
                if (className.equals(name)) {
                    return defineClass(className, bytes, 0, bytes.length);
                }
                throw new ClassNotFoundException(className);
            }
        };
        Class<?> loaded = hiding.loadClass(name);
        assertThrows(NoClassDefFoundError.class, () -> loaded.getMethod("equals", Object.class),
                "the premise: reflecting on the class fails");
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, Object> cache = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            Object value;
            try {
                value = loaded.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            d.agentCheck(cache, "k", true, true);
            d.agentAct(cache, "k", value, false);
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()), "unreadable equality keeps the verdict");
    }

    /** Kept in a map that only compares its keys, as a {@code ConcurrentSkipListMap} does. */
    private record ComparedOnly(int id) implements Comparable<ComparedOnly> {
        @Override
        public int compareTo(ComparedOnly other) {
            return Integer.compare(id, other.id);
        }

        @Override
        public int hashCode() {
            throw new UnsupportedOperationException("compare it, do not hash it");
        }
    }

    @Test
    void aKeyThatCannotBeHashedNeverFailsThePut() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<ComparedOnly, String> sorted = new java.util.concurrent.ConcurrentSkipListMap<>();
        ComparedOnly key = new ComparedOnly(1);
        sorted.put(key, "the map itself never hashes it");

        on("putter", () -> {
            d.agentCheck(sorted, key, true, true);
            d.agentAct(sorted, key, "value", false);
            d.recordCheckThenAct(sorted, key, "get-then-put", Thread.currentThread());
        });

        assertFalse(d.analyze().hasIssues(), "it cannot tell the updates of one key together");
    }

    @Test
    void aKeyWhoseEqualsThrowsNeverFailsThePut() throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<Object, String> map = new java.util.concurrent.ConcurrentHashMap<>();
        Object key = new Object() {
            @Override
            public boolean equals(Object other) {
                throw new UnsupportedOperationException("no equals");
            }

            @Override
            public int hashCode() {
                return 1;
            }
        };

        on("putter", () -> {
            d.agentCheck(map, key, true, true);
            d.agentCheckSettled(map, "another");
            d.agentPutIfAbsent(map, "another", "mine", "theirs");
            d.agentAct(map, "another", "value", false);
        });

        assertFalse(d.analyze().hasIssues(), "no check of that key was seen");
    }

    @Test
    void aWovenMissFillOfAFreshCounterStaysAVerdict() throws Exception {
        // get, on a miss put(new AtomicInteger()), then increment: the loser counts into a counter
        // the map no longer holds. An atomic exists to be changed, so its fill is the lost update.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, java.util.concurrent.atomic.AtomicInteger> counts = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            var counter = new java.util.concurrent.atomic.AtomicInteger();
            d.agentCheck(counts, "k", true, true);
            d.agentAct(counts, "k", counter, false);
            counter.incrementAndGet();
        });
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    @Test
    void aWovenMissFillOfAListAddedToAfterThePutStaysAVerdict() throws Exception {
        // The multimap bug: each caller puts an empty list, equal to every other, then adds to it.
        // The loser's element went into a list the map dropped.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, java.util.List<String>> members = new ConcurrentHashMap<>();
        java.util.List<java.util.List<String>> lists = new java.util.concurrent.CopyOnWriteArrayList<>();
        byTwoThreads(() -> {
            java.util.List<String> list = new java.util.ArrayList<>();
            d.agentCheck(members, "group", true, true);
            d.agentAct(members, "group", list, false);
            lists.add(list);
        });
        // Both puts land before either add, as they do when the race is real, so the two fills
        // compare equal; only the adds afterwards show the lists were meant to be changed.
        lists.forEach(list -> list.add("member"));
        var report = d.analyze();
        assertEquals(TrustTier.VERDICT, tierOf(report), report.toString());
    }

    /** A list of the program's own, whose {@code size()} may load it from a database. */
    private static final class LazyList extends java.util.AbstractList<String> {

        @Override
        public String get(int index) {
            throw new AssertionError("the detector read an element of the program's list");
        }

        @Override
        public int size() {
            throw new AssertionError("the detector asked the program's list for its size");
        }
    }

    @Test
    void aFillWhoseSizeMayNotBeAskedStaysAVerdictAndIsNotAsked() throws Exception {
        // Nothing says whether such a list was changed after the put, so the finding keeps its tier.
        List<java.util.function.Supplier<List<String>>> fills = List.of(LazyList::new,
                () -> java.util.Collections.synchronizedList(new java.util.ArrayList<>()));
        for (var fill : fills) {
            var d = new NonAtomicConcurrentMapUpdateDetector();
            ConcurrentMap<String, List<String>> members = new ConcurrentHashMap<>();
            byTwoThreads(() -> {
                d.agentCheck(members, "group", true, true);
                d.agentAct(members, "group", fill.get(), false);
            });
            var report = d.analyze();
            assertEquals(TrustTier.VERDICT, tierOf(report), report.toString());
        }
    }

    @Test
    void aPutNeverWaitsForAnotherThreadsList() throws Exception {
        // The first caller goes on using its list under the list's own monitor until the second one is done.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, List<String>> members = new ConcurrentHashMap<>();
        List<String> first = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        List<String> second = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.function.Consumer<List<String>> fill = list -> {
            d.agentCheck(members, "group", true, true);
            d.agentAct(members, "group", list, false);
        };
        on("first", () -> fill.accept(first));
        Thread other = new Thread(() -> fill.accept(second));
        synchronized (first) {
            other.start();
            other.join(5_000);
            assertFalse(other.isAlive(), "the detector took the monitor of a list the program holds");
        }
        assertEquals(TrustTier.VERDICT, tierOf(d.analyze()));
    }

    @Test
    void aWovenMissFillOfAListNobodyChangesIsAPrompt() throws Exception {
        // EclipseLink's cached update calls: a list built complete before the put, of elements
        // with identity equality, so two fills compare unequal, and nobody changes it afterwards.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<String, java.util.List<Object>> calls = new ConcurrentHashMap<>();
        byTwoThreads(() -> {
            java.util.List<Object> built = new java.util.ArrayList<>(java.util.List.of(new Plan()));
            d.agentCheck(calls, "update", true, true);
            d.agentAct(calls, "update", built, false);
        });
        assertEquals(TrustTier.PROMPT, tierOf(d.analyze()));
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

    /**
     * One thread kept across steps, as a real worker's add and its recheck are one thread's
     * (#2101): reads are followed per thread, and {@link #on} starts a new thread each time.
     */
    private static final class Worker implements AutoCloseable {
        private final java.util.concurrent.ExecutorService thread;

        Worker(String name) {
            thread = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, name));
        }

        void run(Runnable body) throws InterruptedException {
            try {
                thread.submit(body).get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                throw new AssertionError("the worker's step failed", e.getCause() != null ? e.getCause() : e);
            }
        }

        @Override
        public void close() {
            thread.shutdownNow();
        }
    }

    /** {@return whether {@code report} names a member whose adder read it back, a confirmed loss (#1955)} */
    private static boolean confirmedLoss(String report) {
        return report.contains("member(s) lost (");
    }

    private static ConcurrentHashMap<String, java.util.Set<String>> roomsWith(java.util.Set<String> set) {
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        rooms.put("lobby", set);
        return rooms;
    }

    /** A woven get of the room, as netty-socketio's join and its read-back make it. */
    private static java.util.Set<String> read(NonAtomicConcurrentMapUpdateDetector d,
                                              Map<String, java.util.Set<String>> rooms, String room) {
        java.util.Set<String> set = rooms.get(room);
        d.agentValueSeen(rooms, room, set);
        return set;
    }

    /** A woven add: numbered, then stored. */
    private static void add(NonAtomicConcurrentMapUpdateDetector d, java.util.Set<String> set, String member) {
        d.agentElementAdding(set, member);
        set.add(member);
    }

    /**
     * Stands for {@code remove(room, Collections.emptySet())} numbered {@code started}: its
     * comparison ran when {@code started} was taken, before any member added after it.
     */
    private static void unlink(NonAtomicConcurrentMapUpdateDetector d, Map<String, java.util.Set<String>> rooms,
                               String room, java.util.Set<String> set, long started) {
        assertTrue(rooms.remove(room, set));
        d.agentValueUnlinked(rooms, room, set, java.util.Collections.emptySet(), started);
    }

    /** One lost join: read, the removal starts, add, read back, unlink. */
    private static void loseOneJoin(NonAtomicConcurrentMapUpdateDetector d, Map<String, java.util.Set<String>> rooms,
                                    String room, String member, String joiner) throws InterruptedException {
        var set = new java.util.concurrent.atomic.AtomicReference<java.util.Set<String>>();
        on(joiner, () -> set.set(read(d, rooms, room)));
        long started = d.agentRemovalStarts();
        on(joiner, () -> {
            add(d, set.get(), member);
            assertSame(set.get(), read(d, rooms, room), "still mapped");
        });
        on("leaver", () -> unlink(d, rooms, room, set.get(), started));
    }

    @Test
    void aMemberAddedAfterTheComparisonAndReadBackBeforeTheUnlinkIsLost() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        loseOneJoin(d, rooms, "lobby", "j", "joiner");
        var report = d.analyze();
        assertTrue(report.hasIssues(), "j was added after the comparison, confirmed, then its set left the map");
        String text = report.toString();
        assertTrue(text.contains("key 'lobby': 1 member(s) lost (") && text.contains("'j' added by thread 'joiner'")
                && text.contains("unlinked by thread 'leaver'"), text);
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList());
    }

    @Test
    void aJoinThatReadsBackAfterTheUnlinkRetriesAndIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        try (Worker joiner = new Worker("joiner")) {
            joiner.run(() -> read(d, rooms, "lobby"));
            long started = d.agentRemovalStarts();
            joiner.run(() -> add(d, set, "j"));
            on("leaver", () -> unlink(d, rooms, "lobby", set, started));
            joiner.run(() -> {
                assertNull(read(d, rooms, "lobby"), "the read-back finds the room gone");
                java.util.Set<String> again = ConcurrentHashMap.newKeySet();
                rooms.put("lobby", again);
                assertSame(again, read(d, rooms, "lobby"));
                add(d, again, "j"); // and retries
            });
        }
        assertFalse(d.analyze().hasIssues(), "the add was never confirmed, and its thread retried the join (#2101)");
    }

    /** One join with no read-back (#2101): read, the removal starts, add, unlink. */
    private static void loseOneUncheckedJoin(NonAtomicConcurrentMapUpdateDetector d,
                                             Map<String, java.util.Set<String>> rooms, Worker joiner)
            throws InterruptedException {
        java.util.Set<String> set = rooms.get("lobby");
        joiner.run(() -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        joiner.run(() -> add(d, set, "j"));
        on("leaver", () -> unlink(d, rooms, "lobby", set, started));
    }

    @Test
    void aMemberAddedAfterTheComparisonAndNeverReadBackIsReportedLower() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        try (Worker joiner = new Worker("joiner")) {
            loseOneUncheckedJoin(d, rooms, joiner);
        }
        var report = d.analyze();
        assertTrue(report.hasIssues(), "j was added after the comparison and its set left the map with it; "
                + "nothing read the room again, so the add was never rechecked (#2101)");
        String text = report.toString();
        assertTrue(text.contains("key 'lobby': 1 member(s) lost unless rechecked") && text.contains("'j' added by thread 'joiner'")
                && text.contains("unlinked by thread 'leaver'"), text);
        assertEquals(List.of(IssueSeverity.MEDIUM),
                report.grades().stream().map(GradedFindings.Grade::severity).toList(),
                "the adder never said it took the member as mapped, so the finding ranks below a confirmed loss");
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList());
    }

    @Test
    void anUncheckedAddWhoseAdderJoinsTheKeyAgainIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        java.util.Set<String> fresh = ConcurrentHashMap.newKeySet();
        try (Worker joiner = new Worker("joiner")) {
            loseOneUncheckedJoin(d, rooms, joiner);
            rooms.put("lobby", fresh);
            joiner.run(() -> {
                assertSame(fresh, read(d, rooms, "lobby"), "the recheck finds another set");
                add(d, fresh, "j"); // and retries
            });
        }
        assertFalse(d.analyze().hasIssues(), "the adder joined the key again after the unlink, as a retrying join does");
    }

    @Test
    void aReadOfTheKeyWithNoRejoinDoesNotExcuseTheAdder() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        try (Worker joiner = new Worker("joiner")) {
            loseOneUncheckedJoin(d, rooms, joiner);
            // A leave starts with the same get: the thread reads the key, finds it gone, and moves on.
            joiner.run(() -> assertNull(read(d, rooms, "lobby")));
        }
        assertTrue(d.analyze().toString().contains("key 'lobby': 1 member(s) lost unless rechecked ('j'"),
                "a read that is not followed by a rejoin says nothing about whether the join was retried");
    }

    @Test
    void anUnreadEqualAddDoesNotHideAConfirmedLoss() throws InterruptedException {
        // The marks are kept per thread in a hash map, so which of the two is judged first follows
        // the threads' hashes: 20 fresh pairs make either order come up.
        for (int trial = 0; trial < 20; trial++) {
            var d = new NonAtomicConcurrentMapUpdateDetector();
            java.util.Set<String> set = ConcurrentHashMap.newKeySet();
            var rooms = roomsWith(set);
            try (Worker unread = new Worker("unread-" + trial); Worker confirmed = new Worker("confirmed-" + trial)) {
                unread.run(() -> read(d, rooms, "lobby"));
                confirmed.run(() -> read(d, rooms, "lobby"));
                long started = d.agentRemovalStarts();
                unread.run(() -> add(d, set, "m"));
                confirmed.run(() -> {
                    add(d, set, "m");
                    assertSame(set, read(d, rooms, "lobby"), "still mapped");
                });
                on("leaver", () -> unlink(d, rooms, "lobby", set, started));
            }
            String text = d.analyze().toString();
            assertTrue(text.contains("key 'lobby': 1 member(s) lost ('m' added by thread 'confirmed-" + trial),
                    "the confirmed add of m is a confirmed loss whichever mark is judged first: " + text);
            assertFalse(text.contains("unless rechecked"), "m is counted once, as the confirmed loss: " + text);
        }
    }

    @Test
    void aRejoinUnderAKeyASortedMapHoldsEqualIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new java.util.concurrent.ConcurrentSkipListMap<String, java.util.Set<String>>(String.CASE_INSENSITIVE_ORDER);
        rooms.put("lobby", ConcurrentHashMap.newKeySet());
        java.util.Set<String> fresh = ConcurrentHashMap.newKeySet();
        try (Worker joiner = new Worker("joiner")) {
            loseOneUncheckedJoin(d, rooms, joiner);
            rooms.put("LOBBY", fresh); // the same room to this map
            joiner.run(() -> {
                assertSame(fresh, read(d, rooms, "LOBBY"));
                add(d, fresh, "j");
            });
        }
        assertFalse(d.analyze().hasIssues(), () -> "the map compares keys with its comparator, which the detector "
                + "cannot follow, so it does not judge unread adds there: " + d.analyze());
    }

    @Test
    void rejoinsStayFollowedPastManyShortLivedThreads() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        // Workers live one round each, as @AsyncTest's do: far more threads join the key over a run
        // than any one collection's marks keep, and every rejoin must still be seen.
        for (int round = 0; round < NonAtomicConcurrentMapUpdateDetector.MAX_MARKS + 50; round++) {
            java.util.Set<String> set = ConcurrentHashMap.newKeySet();
            rooms.put("lobby", set);
            String member = "j" + round;
            try (Worker joiner = new Worker("joiner-" + round)) {
                joiner.run(() -> read(d, rooms, "lobby"));
                long started = d.agentRemovalStarts();
                joiner.run(() -> add(d, set, member));
                on("leaver", () -> unlink(d, rooms, "lobby", set, started));
                joiner.run(() -> {
                    assertNull(read(d, rooms, "lobby"), "the recheck finds the room gone");
                    java.util.Set<String> again = ConcurrentHashMap.newKeySet();
                    rooms.put("lobby", again);
                    assertSame(again, read(d, rooms, "lobby"));
                    add(d, again, member); // and rejoins
                });
                rooms.remove("lobby");
            }
        }
        assertFalse(d.analyze().hasIssues(), () -> "every adder rejoined after its unlink: " + d.analyze());
    }

    @Test
    void uncheckedAddsStayCountedPastManyShortLivedThreads() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        int rounds = NonAtomicConcurrentMapUpdateDetector.MAX_MARKS + 50;
        for (int round = 0; round < rounds; round++) {
            rooms.put("lobby", ConcurrentHashMap.newKeySet());
            try (Worker joiner = new Worker("joiner-" + round)) {
                loseOneUncheckedJoin(d, rooms, joiner);
            }
        }
        String text = d.analyze().toString();
        assertTrue(text.contains("key 'lobby': " + rounds + " member(s) lost unless rechecked"),
                () -> "each of the " + rounds + " short-lived adders lost its member unread: " + text);
    }

    @Test
    void anotherThreadsJoinDoesNotExcuseTheAdder() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        try (Worker joiner = new Worker("joiner")) {
            loseOneUncheckedJoin(d, rooms, joiner);
        }
        java.util.Set<String> fresh = ConcurrentHashMap.newKeySet();
        rooms.put("lobby", fresh);
        on("bystander", () -> {
            assertSame(fresh, read(d, rooms, "lobby"));
            add(d, fresh, "b");
        });
        assertTrue(d.analyze().toString().contains("1 member(s) lost unless rechecked"),
                "only the adder's own rejoin says it retried");
    }

    @Test
    void aMemberThatLeftBeforeTheUnlinkIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("joiner", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("joiner", () -> {
            add(d, set, "j");
            read(d, rooms, "lobby");
            set.remove("j");
        });
        on("leaver", () -> unlink(d, rooms, "lobby", set, started));
        assertFalse(d.analyze().hasIssues(), "the set was empty when it left the map");
    }

    @Test
    void anUnlinkComparedWithTheLiveCollectionItselfIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("joiner", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("joiner", () -> {
            add(d, set, "j");
            read(d, rooms, "lobby");
        });
        on("closer", () -> {
            assertTrue(rooms.remove("lobby", set));
            d.agentValueUnlinked(rooms, "lobby", set, set, started);
        });
        assertFalse(d.analyze().hasIssues(), "remove(key, liveSet) discards its members on purpose");
    }

    // ---- #2115: an emptiness check, then remove(key, sameQueue) ----

    /** A queue held as a concurrent map's value under "jobs", and the map. */
    private static ConcurrentHashMap<String, java.util.Queue<String>> jobsWith(java.util.Queue<String> queue) {
        var jobs = new ConcurrentHashMap<String, java.util.Queue<String>>();
        jobs.put("jobs", queue);
        return jobs;
    }

    /** A woven get of the queue. */
    private static java.util.Queue<String> readQueue(NonAtomicConcurrentMapUpdateDetector d,
                                                    Map<String, java.util.Queue<String>> jobs) {
        java.util.Queue<String> queue = jobs.get("jobs");
        d.agentValueSeen(jobs, "jobs", queue);
        return queue;
    }

    /** A woven {@code isEmpty}: numbered, asked, then recorded with its answer. */
    private static boolean isEmpty(NonAtomicConcurrentMapUpdateDetector d, java.util.Collection<String> queue) {
        long checkedAt = d.agentEmptinessChecking(queue);
        boolean empty = queue.isEmpty();
        d.agentEmptinessSeen(queue, empty, checkedAt);
        return empty;
    }

    /** A producer's offer to the mapped queue, read back while still mapped. */
    private static void offerAndReadBack(NonAtomicConcurrentMapUpdateDetector d,
                                         Map<String, java.util.Queue<String>> jobs, String job)
            throws InterruptedException {
        on("producer", () -> {
            java.util.Queue<String> queue = readQueue(d, jobs);
            d.agentElementAdding(queue, job);
            queue.offer(job);
            assertSame(queue, readQueue(d, jobs), "still mapped");
        });
    }

    /** The drainer's {@code remove("jobs", queue)}, comparing the queue with itself. */
    private static void removeSame(NonAtomicConcurrentMapUpdateDetector d,
                                   Map<String, java.util.Queue<String>> jobs, java.util.Queue<String> queue) {
        long started = d.agentRemovalStarts();
        assertTrue(jobs.remove("jobs", queue));
        d.agentValueUnlinked(jobs, "jobs", queue, queue, started);
    }

    @Test
    void anOfferBetweenAnEmptinessCheckAndARemovalOfTheSameQueueIsLost() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, readQueue(d, jobs)), "the drainer sees the queue empty"));
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(() -> removeSame(d, jobs, queue));
        }
        String text = d.analyze().toString();
        assertTrue(text.contains("key 'jobs': 1 member(s) lost (") && text.contains("'job-1' added by thread 'producer'")
                && text.contains("unlinked by thread 'drainer'"), "the drainer decided on an empty queue, and the "
                + "removal it made on that decision took job-1 with it (#2115): " + text);
    }

    @Test
    void aRemovalOfTheSameQueueAfterItWasSeenHoldingJobsIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>(List.of("job-0"));
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertFalse(isEmpty(d, readQueue(d, jobs))));
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(() -> removeSame(d, jobs, queue));
        }
        assertFalse(d.analyze().hasIssues(), "the drainer saw jobs in the queue and dropped it anyway: a discard "
                + "on purpose, like remove(key, liveSet)");
    }

    @Test
    void anEmptinessCheckBeforeALaterReadDecidesNothing() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, readQueue(d, jobs))));
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(() -> {
                readQueue(d, jobs); // read again: the removal below is decided on this read, not the check
                removeSame(d, jobs, queue);
            });
        }
        assertFalse(d.analyze().hasIssues(), "the emptiness check came before the drainer's last read of the "
                + "entry, so the removal is not the one it decided");
    }

    @Test
    void anOfferBeforeTheEmptinessCheckIsNotCounted() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(() -> {
                readQueue(d, jobs);
                // Stands for a check that read the queue before job-1 stored, so it found it empty
                // although job-1 is in it now: only the add's number, older than the check's,
                // keeps job-1 out of the count.
                d.agentEmptinessSeen(queue, true, d.agentEmptinessChecking(queue));
            });
            drainer.run(() -> removeSame(d, jobs, queue));
        }
        assertEquals(List.of("job-1"), List.copyOf(queue), "job-1 left the map in the queue");
        assertFalse(d.analyze().hasIssues(), "the only offer was numbered before the check");
    }

    @Test
    void anAddNumberedWhileTheCheckRanIsCounted() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        long[] checkedAt = new long[1];
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> {
                readQueue(d, jobs);
                checkedAt[0] = d.agentEmptinessChecking(queue); // numbered, then the isEmpty call runs
            });
            offerAndReadBack(d, jobs, "job-1"); // numbered after the check began, stored after it read
            drainer.run(() -> {
                d.agentEmptinessSeen(queue, true, checkedAt[0]);
                removeSame(d, jobs, queue);
            });
        }
        String text = d.analyze().toString();
        assertTrue(text.contains("key 'jobs': 1 member(s) lost ("), "the check is numbered before it asks, so "
                + "an add numbered while it ran is after it (#2115 review): " + text);
    }

    @Test
    void aDrainerThatRechecksTheQueueItDroppedLosesNothing() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, readQueue(d, jobs))));
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(() -> {
                removeSame(d, jobs, queue);
                assertEquals("job-1", queue.poll(), "the drainer runs what landed after its check");
            });
        }
        assertFalse(d.analyze().hasIssues(), "the job was taken out of the dropped queue and run, so nothing "
                + "was lost; a finding here is the false HIGH the #2115 review found");
    }

    @Test
    void theDrainersOwnAddAfterItsCheckDecidesNothing() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, readQueue(d, jobs))));
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(() -> {
                d.agentElementAdding(queue, "own");
                queue.offer("own");
                removeSame(d, jobs, queue);
            });
        }
        assertFalse(d.analyze().hasIssues(), "the drainer added to the queue after finding it empty, so its "
                + "removal is not one the check decided");
    }

    @Test
    void aCheckFromAnEarlierRoundDecidesNothing() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var scope = new SelfGuard.Scope();
        scope.markInvocationStart();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(boundTo(scope, () -> assertTrue(isEmpty(d, readQueue(d, jobs)))));
            scope.markInvocationStart();
            offerAndReadBack(d, jobs, "job-1");
            drainer.run(boundTo(scope, () -> removeSame(d, jobs, queue)));
        }
        assertFalse(d.analyze().hasIssues(), "the check was made in the round before: the removal holding the "
                + "queue since is not one it decided");
    }

    @Test
    void anUnreadOfferAfterTheCheckIsLostUnlessRechecked() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, readQueue(d, jobs))));
            on("producer", () -> {
                java.util.Queue<String> mapped = readQueue(d, jobs); // computeIfAbsent(k).offer(job): no read-back
                d.agentElementAdding(mapped, "job-1");
                mapped.offer("job-1");
            });
            drainer.run(() -> removeSame(d, jobs, queue));
        }
        String text = d.analyze().toString();
        assertTrue(text.contains("key 'jobs': 1 member(s) lost unless rechecked")
                && text.contains("found the collection empty with isEmpty()"), "an offer the producer never read "
                + "back, left in the queue the drainer dropped after its check (#2101, #2115): " + text);
    }

    @Test
    void anUnreadOfferTheDrainerTookOutIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Queue<String> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        var jobs = jobsWith(queue);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, readQueue(d, jobs))));
            on("producer", () -> {
                java.util.Queue<String> mapped = readQueue(d, jobs);
                d.agentElementAdding(mapped, "job-1");
                mapped.offer("job-1");
            });
            drainer.run(() -> {
                removeSame(d, jobs, queue);
                assertEquals("job-1", queue.poll());
            });
        }
        assertFalse(d.analyze().hasIssues(), "the drainer ran the job it found in the queue it dropped");
    }

    @Test
    void aMemberTheComparedValueHoldsIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("joiner", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("joiner", () -> {
            add(d, set, "j");
            read(d, rooms, "lobby");
        });
        on("closer", () -> {
            assertTrue(rooms.remove("lobby", set));
            d.agentValueUnlinked(rooms, "lobby", set, java.util.Set.of("j"), started);
        });
        assertFalse(d.analyze().hasIssues(), "the removal expected j in the set it dropped");
    }

    @Test
    void aMemberAddedBeforeTheRemovalStartedIsSilent() throws InterruptedException {
        // A swap: the hook read A, another thread replaced A with an empty B, and the removal dropped
        // B. A's members were all added before the removal started, so none of them is its loss.
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> a = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(a);
        on("joiner", () -> {
            read(d, rooms, "lobby");
            add(d, a, "j");
            read(d, rooms, "lobby");
        });
        long started = d.agentRemovalStarts();
        on("leaver", () -> {
            rooms.put("lobby", ConcurrentHashMap.newKeySet());
            assertTrue(rooms.remove("lobby", java.util.Collections.emptySet()));
            d.agentValueUnlinked(rooms, "lobby", a, java.util.Collections.emptySet(), started);
        });
        assertFalse(d.analyze().hasIssues(), "j was in A long before this removal, which never compared A");
    }

    @Test
    void aStaleMarkSatisfiedByAnotherThreadsEqualMemberIsNoConfirmedLoss() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        set.add("n");
        var rooms = roomsWith(set);
        on("first", () -> {
            read(d, rooms, "lobby");
            add(d, set, "m");
            read(d, rooms, "lobby");  // confirmed, then left
            set.remove("m");
        });
        set.remove("n");
        on("second", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("second", () -> add(d, set, "m")); // after the comparison, never read back
        on("leaver", () -> unlink(d, rooms, "lobby", set, started));
        String text = d.analyze().toString();
        assertFalse(confirmedLoss(text), "second's m was never confirmed, and first's mark is older than the removal: " + text);
        assertTrue(text.contains("1 member(s) lost unless rechecked ('m' added by thread 'second'"),
                "second added m after the comparison and never read the room again (#2101): " + text);
    }

    @Test
    void aReAddThatLandsWhileTheUnlinkIsJudgedIsNoConfirmedLoss() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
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
        var rooms = roomsWith(set);
        var started = new java.util.concurrent.atomic.AtomicLong();
        var rejoined = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread joiner = new Thread(() -> {
            try {
                read(d, rooms, "lobby");
                started.set(d.agentRemovalStarts());
                add(d, set, "j");
                read(d, rooms, "lobby");          // confirmed
                set.remove("j");                  // left
                read(d, rooms, "lobby");          // rejoins: its last read
                rejoined.countDown();
                awaitLatch(judging);
                add(d, set, "j");                 // numbered, then stored, during the judgement
                reAdded.countDown();
            } catch (Throwable e) {
                failure.set(e);
            }
        }, "joiner");
        joiner.start();
        awaitLatch(rejoined);
        on("leaver", () -> {
            assertTrue(rooms.remove("lobby", set));
            armed.set(true);
            d.agentValueUnlinked(rooms, "lobby", set, java.util.Collections.emptySet(), started.get());
        });
        joiner.join();
        assertNull(failure.get(), () -> "joiner failed: " + failure.get());
        assertTrue(set.contains("j"), "the re-add went into the unlinked set");
        var report = d.analyze();
        assertFalse(confirmedLoss(report.toString()), () -> "the re-add came after the joiner's last read of the set: " + report);
        assertTrue(report.toString().contains("1 member(s) lost unless rechecked ('j' added by thread 'joiner'"),
                () -> "the re-add went into the unlinked set and the joiner never read the room again (#2101): " + report);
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
    void aCollectionReadUnderASecondKeyIsNotJudged() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        rooms.put("alias", set);
        on("joiner", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("joiner", () -> {
            add(d, set, "j");
            read(d, rooms, "alias"); // the read-back goes through a key that still maps the set
        });
        on("leaver", () -> unlink(d, rooms, "lobby", set, started));
        assertTrue(rooms.get("alias").contains("j"), "j is still mapped, under the other key");
        assertFalse(d.analyze().hasIssues(), "a set mapped twice is never judged");
    }

    @Test
    void anUnlinkUnderAnotherKeyThanTheReadIsNotJudged() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("joiner", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("joiner", () -> {
            add(d, set, "j");
            read(d, rooms, "lobby");
        });
        on("leaver", () -> {
            var other = new ConcurrentHashMap<String, java.util.Set<String>>();
            other.put("lobby", set);
            assertTrue(other.remove("lobby", set));
            d.agentValueUnlinked(other, "lobby", set, java.util.Collections.emptySet(), started);
        });
        assertFalse(d.analyze().hasIssues(), "the map the joiner read still holds the set");
    }

    @Test
    void everyRoomIsReportedPastTheNamedMembersCap() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        int roomCount = NonAtomicConcurrentMapUpdateDetector.MAX_LOST_SHOWN + 2;
        for (int i = 0; i < roomCount; i++) {
            rooms.put("room-" + i, ConcurrentHashMap.newKeySet());
            loseOneJoin(d, rooms, "room-" + i, "j" + i, "joiner-" + i);
        }
        var report = d.analyze();
        assertEquals(roomCount, report.violations.size(), report::toString);
        for (int i = 0; i < roomCount; i++) {
            String room = "room-" + i;
            assertTrue(report.violations.stream().anyMatch(v -> v.contains("key '" + room + "': 1 member(s) lost (")),
                    report::toString);
        }
    }

    @Test
    void aRoomLosingMoreThanItNamesSaysSo() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        int lost = NonAtomicConcurrentMapUpdateDetector.MAX_LOST_SHOWN + 2;
        for (int i = 0; i < lost; i++) {
            rooms.put("lobby", ConcurrentHashMap.newKeySet());
            loseOneJoin(d, rooms, "lobby", "j" + i, "joiner-" + i);
        }
        var report = d.analyze();
        assertEquals(1, report.violations.size(), report::toString);
        String text = report.violations.get(0);
        assertTrue(text.contains("key 'lobby': " + lost + " member(s) lost (") && text.contains(" and others"), text);
    }

    @Test
    void anEqualMemberAddedByTwoThreadsIsOneLoss() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("first", () -> read(d, rooms, "lobby"));
        on("second", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("first", () -> {
            add(d, set, "m");
            read(d, rooms, "lobby");
        });
        on("second", () -> {
            add(d, set, "m");
            read(d, rooms, "lobby");
        });
        on("leaver", () -> unlink(d, rooms, "lobby", set, started));
        assertTrue(d.analyze().toString().contains("1 member(s) lost ("), d.analyze()::toString);
    }

    @Test
    void anUnreadableComparedValueIsSilent() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("joiner", () -> read(d, rooms, "lobby"));
        long started = d.agentRemovalStarts();
        on("joiner", () -> {
            add(d, set, "j");
            read(d, rooms, "lobby");
        });
        java.util.Set<String> unreadable = new java.util.AbstractSet<>() {
            @Override
            public java.util.Iterator<String> iterator() {
                return java.util.Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean contains(Object o) {
                throw new IllegalStateException("unreadable");
            }
        };
        on("leaver", () -> {
            assertTrue(rooms.remove("lobby", set));
            d.agentValueUnlinked(rooms, "lobby", set, unreadable, started);
        });
        assertFalse(d.analyze().hasIssues(), "an unreadable compared value may have held j");
    }

    @Test
    void collectionsPastTheCapAreNamedInTheFinding() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = new ConcurrentHashMap<String, java.util.Set<String>>();
        rooms.put("lobby", ConcurrentHashMap.newKeySet());
        var kept = new ArrayList<java.util.Set<String>>();
        on("filler", () -> {
            read(d, rooms, "lobby");
            for (int i = 1; i <= NonAtomicConcurrentMapUpdateDetector.MAX_HELD_VALUES; i++) {
                java.util.Set<String> s = ConcurrentHashMap.newKeySet();
                kept.add(s); // held strongly here, so no entry is collected
                d.agentValueSeen(rooms, "filler-" + i, s);
            }
        });
        loseOneJoin(d, rooms, "lobby", "j", "joiner");
        assertTrue(d.analyze().toString().contains("1 collection(s) were not followed"), d.analyze()::toString);
        assertEquals(NonAtomicConcurrentMapUpdateDetector.MAX_HELD_VALUES, kept.size());
    }

    @Test
    void aCollectionTheAdderNeverReadIsNoConfirmedLoss() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        java.util.Set<String> set = ConcurrentHashMap.newKeySet();
        var rooms = roomsWith(set);
        on("other", () -> read(d, rooms, "lobby")); // something is followed, but not by the joiner
        long started = d.agentRemovalStarts();
        on("joiner", () -> add(d, set, "j"));
        on("leaver", () -> unlink(d, rooms, "lobby", set, started));
        String text = d.analyze().toString();
        assertFalse(confirmedLoss(text), "no thread confirmed the set was mapped after adding: " + text);
        assertTrue(text.contains("1 member(s) lost unless rechecked ('j' added by thread 'joiner'"),
                "the joiner's add landed after the comparison and was unlinked unread (#2101): " + text);
    }

    /** A set the map holds under "lobby", with nobody in it. */
    private static java.util.Set<String> emptyRoomIn(Map<String, java.util.Set<String>> rooms) {
        java.util.Set<String> room = ConcurrentHashMap.newKeySet();
        rooms.put("lobby", room);
        return room;
    }

    /** One join lost to a removal that had found the room empty and compares it with itself. */
    private static void loseOneJoinToAnEmptinessCheck(NonAtomicConcurrentMapUpdateDetector d,
                                                      Map<String, java.util.Set<String>> rooms, String member,
                                                      boolean readsBack) throws InterruptedException {
        java.util.Set<String> room = emptyRoomIn(rooms);
        try (Worker drainer = new Worker("drainer")) {
            drainer.run(() -> assertTrue(isEmpty(d, read(d, rooms, "lobby")), "the drainer sees the room empty"));
            on("late", () -> {
                add(d, read(d, rooms, "lobby"), member);
                if (readsBack) {
                    assertSame(room, read(d, rooms, "lobby"), "still mapped");
                }
            });
            drainer.run(() -> {
                long started = d.agentRemovalStarts();
                assertTrue(rooms.remove("lobby", room));
                d.agentValueUnlinked(rooms, "lobby", room, room, started);
            });
        }
    }

    @Test
    void aKeyThatLostMembersInBothWaysNamesBothRemovals() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        loseOneJoin(d, rooms, "lobby", "compared", "joiner");
        loseOneJoinToAnEmptinessCheck(d, rooms, "emptied", true);

        String text = d.analyze().toString();
        assertTrue(text.contains("key 'lobby': 2 member(s) lost (") && text.contains("'compared' added by thread 'joiner'")
                && text.contains("'emptied' added by thread 'late'"), text);
        assertTrue(text.contains("a conditional remove(key, value) that had compared the collection without it, or a "
                + "remove(key, sameQueue) made after"), text);
    }

    @Test
    void aKeyWithUnreadAddsBehindBothRemovalsNamesBothChecks() throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var rooms = roomsWith(ConcurrentHashMap.newKeySet());
        try (Worker joiner = new Worker("joiner")) {
            loseOneUncheckedJoin(d, rooms, joiner);
        }
        loseOneJoinToAnEmptinessCheck(d, rooms, "emptied", false);

        String text = d.analyze().toString();
        assertFalse(confirmedLoss(text), "neither adder read the room back: " + text);
        assertTrue(text.contains("had compared the collection without it, or the removing thread found the collection "
                + "empty with isEmpty()"), text);
    }

    /** A ConcurrentHashMap of the user's, whose get may do anything. */
    private static final class UserConcurrentMap extends java.util.concurrent.ConcurrentHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    /** Only a map whose get has no effect has its collection values followed (#2103). */
    @Test
    void onlyAMapWhoseGetHasNoEffectIsFollowed() {
        assertTrue(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(new java.util.concurrent.ConcurrentHashMap<>()));
        assertTrue(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(new java.util.Hashtable<>()));
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(new UserConcurrentMap()),
                "a ConcurrentMap class outside the JDK");
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(new java.util.Properties()),
                "a Hashtable subclass");
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(new java.util.HashMap<>()),
                "a plain map has no monitor of its own");
        java.util.Hashtable<Object, Object> table = new java.util.Hashtable<>();
        assertSame(table, NonAtomicConcurrentMapUpdateDetector.removalMonitorOf(table));
        assertNull(NonAtomicConcurrentMapUpdateDetector.removalMonitorOf(new java.util.concurrent.ConcurrentHashMap<>()));
    }

    /**
     * What a synchronizedMap wraps can be read once the agent opened java.util, which another test in this JVM may have
     * done, so what must hold either way is asked.
     */
    @Test
    void aSynchronizedMapIsFollowedOnlyWhenWhatItWrapsIsReadAndKnown() {
        Map<Object, Object> wrapper = java.util.Collections.synchronizedMap(new java.util.HashMap<>());
        boolean readable = SynchronizedMutexes.backingMapOf(wrapper) != null;
        assertEquals(readable, NonAtomicConcurrentMapUpdateDetector.followsValuesOf(wrapper));
        assertSame(SynchronizedMutexes.mapMutexOf(wrapper), NonAtomicConcurrentMapUpdateDetector.removalMonitorOf(wrapper));

        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(java.util.Collections.synchronizedMap(
                new java.util.LinkedHashMap<>(16, 0.75f, true))), "a get moves the entry");
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(java.util.Collections.synchronizedMap(
                new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER))), "one key to the map, two to equals");
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(java.util.Collections.synchronizedMap(
                new java.util.IdentityHashMap<>())), "two keys to the map, one to equals");
    }

    // ---- #2033: a conditional removal that reports success more often than there were entries

    private static List<String> overClaims(NonAtomicConcurrentMapUpdateDetector d) {
        return d.analyze().violations.stream()
                .filter(v -> v.contains("succeeded more often than there were entries to remove")).toList();
    }

    @Test
    void removalsTwoPastTheCreationsOfARoundAreReported() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        d.agentClaim(map, "job", false, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 0);
        List<String> found = overClaims(d);
        assertEquals(1, found.size(), "one creation, at most one entry already there, three removals told true");
        assertTrue(found.get(0).contains("in 1 round(s), up to 3 removal(s) of one key answered success after 1 creation"),
                found.get(0));
    }

    @Test
    void oneRemovalPastTheCreationsIsTheEntryTheRoundBeganWith() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        d.agentClaim(map, "job", false, 0);
        d.agentClaim(map, "job", true, 1);
        d.agentClaim(map, "job", false, 1);
        d.agentClaim(map, "job", true, 1);
        assertEquals(List.of(), overClaims(d), "created in round 0, removed, created and removed again in round 1");
    }

    @Test
    void eachRoundIsCountedApart() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        d.agentClaim(map, "job", false, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 1);
        d.agentClaim(map, "job", true, 1);
        d.agentClaim(map, "job", false, 2);
        d.agentClaim(map, "job", true, 2);
        List<String> found = overClaims(d);
        assertEquals(1, found.size(), "round 1 removed twice what nothing created that round");
        assertTrue(found.get(0).contains("in 1 round(s), up to 2 removal(s) of one key answered success after 0 creation"),
                found.get(0));
    }

    @Test
    void theWorstRoundIsTheOneShown() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        d.agentClaim(map, "job", false, 0);
        for (int round = 0; round < 2; round++) {
            for (int removal = 0; removal < (round == 0 ? 4 : 2); removal++) {
                d.agentClaim(map, "job", true, round);
            }
        }
        List<String> found = overClaims(d);
        assertEquals(1, found.size());
        assertTrue(found.get(0).contains("in 2 round(s), up to 4 removal(s) of one key answered success after 1 creation"),
                found.get(0));
        assertTrue(found.get(0).contains("(key job;"), "named once: " + found.get(0));
    }

    @Test
    void everyKeyRemovedTooOftenIsNamedInTheMapsFinding() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        for (String key : List.of("a", "b")) {
            d.agentClaim(map, key, false, 0);
            for (int removal = 0; removal < 3; removal++) {
                d.agentClaim(map, key, true, 0);
            }
        }
        List<String> found = overClaims(d);
        assertEquals(1, found.size());
        assertTrue(found.get(0).contains("(keys a, b;") || found.get(0).contains("(keys b, a;"), found.get(0));
    }

    @Test
    void aKeyNoCountedCallEverCreatedIsNotJudged() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        for (int i = 0; i < 8; i++) {
            d.agentClaim(map, "k", true, 0); // a cache's own loader created each, unseen, then invalidate removed it
        }
        assertEquals(List.of(), overClaims(d), "nothing says those entries were not there");
    }

    @Test
    void aMapAComputeTouchedIsNotJudged() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        d.agentClaimsUntracked(map);
        d.agentClaim(map, "job", false, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 0);
        assertEquals(List.of(), overClaims(d), "a compute or merge may have created entries the count never saw");
    }

    @Test
    void aMapTouchedByAComputeAfterItsCountStartedIsNotJudged() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        d.agentClaim(map, "job", false, 0);
        d.agentClaimsUntracked(map);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "job", true, 0);
        assertEquals(List.of(), overClaims(d));
    }

    @Test
    void aMapOrderedByItsOwnComparatorIsNotJudged() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentSkipListMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        d.agentClaim(map, "Job", false, 0);
        d.agentClaim(map, "Job", false, 0);
        d.agentClaim(map, "job", true, 0);
        d.agentClaim(map, "JOB", true, 0);
        d.agentClaim(map, "job", true, 0);
        assertEquals(List.of(), overClaims(d), "three spellings of one entry are one key to this map");
    }

    @Test
    void keysAreCountedApart() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, String>();
        for (String key : List.of("a", "b", "c")) {
            d.agentClaim(map, key, false, 0);
            d.agentClaim(map, key, true, 0);
        }
        assertEquals(List.of(), overClaims(d), "each key created once and removed once");
    }

    /** A key whose text form throws: the report names it by a label, and recording never calls it. */
    private static final class Unprintable {
        @Override
        public String toString() {
            throw new IllegalStateException("no text form");
        }
    }

    @Test
    void aKeyWhoseToStringThrowsIsReportedUnderALabel() {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<Object, String>();
        Object key = new Unprintable();
        d.agentClaim(map, key, false, 0);
        d.agentClaim(map, key, true, 0);
        d.agentClaim(map, key, true, 0);
        d.agentClaim(map, key, true, 0);
        d.agentClaim(map, key, true, 1); // judges round 0 on the recording thread: no toString there
        assertEquals(1, overClaims(d).size(), d.analyze().toString());
    }
}
