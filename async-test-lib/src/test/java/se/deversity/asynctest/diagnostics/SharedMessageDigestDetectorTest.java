package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import java.security.Signature;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.IsolatedJvm;

import static org.junit.jupiter.api.Assertions.*;

@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
public class SharedMessageDigestDetectorTest {

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    private static Cipher cipher() {
        try {
            return Cipher.getInstance("AES/CBC/PKCS5Padding");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Mac mac() {
        try {
            return Mac.getInstance("HmacSHA256");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Signature signature() {
        try {
            return Signature.getInstance("SHA256withRSA");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void testNoIssuesWhenEmpty() {
        var d = new SharedMessageDigestDetector();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNoIssueWhenSingleThread() {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, "sha256", Thread.currentThread());
        d.recordAccess(md, "sha256", Thread.currentThread());
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testDetectsSharedDigest() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, "sha256", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(md, "sha256", Thread.currentThread()));
        t2.start();
        t2.join();
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("sha256"));
        assertTrue(d.analyze().violations.get(0).contains("2"));
        assertTrue(d.analyze().violations.get(0).contains("never declared is not observed"));
    }

    @Test
    void testSeparateDigestPerThreadNoIssue() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md1 = sha256();
        MessageDigest md2 = sha256();
        d.recordAccess(md1, "md1", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(md2, "md2", Thread.currentThread()));
        t2.start();
        t2.join();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testAutoLabelFromClassName() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, null, Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(md, null, Thread.currentThread()));
        t2.start();
        t2.join();
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("SHA-256") ||
                   d.analyze().violations.get(0).contains("MessageDigest"));
    }

    @Test
    void testNullSafety() {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        assertDoesNotThrow(() -> {
            d.recordAccess(null, "x", Thread.currentThread());
            d.recordAccess(md, "x", null);
        });
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testReportToStringContainsFixHint() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, "md", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(md, "md", Thread.currentThread()));
        t2.start();
        t2.join();
        String s = d.analyze().toString();
        assertTrue(s.contains("SHARED MESSAGE DIGEST"));
        assertTrue(s.contains("Why"));
    }

    @Test
    void testDetectsSharedCipher() throws Exception {
        var d = new SharedMessageDigestDetector();
        Cipher c = cipher();
        d.recordAccess(c, "aes-cipher", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(c, "aes-cipher", Thread.currentThread()));
        t2.start();
        t2.join();
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("aes-cipher"));
        assertTrue(d.analyze().violations.get(0).contains("Cipher"));
    }

    @Test
    void testDetectsSharedMac() throws Exception {
        var d = new SharedMessageDigestDetector();
        Mac m = mac();
        d.recordAccess(m, "hmac-sha256", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(m, "hmac-sha256", Thread.currentThread()));
        t2.start();
        t2.join();
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("hmac-sha256"));
        assertTrue(d.analyze().violations.get(0).contains("Mac"));
    }

    @Test
    void testDetectsSharedSignature() throws Exception {
        var d = new SharedMessageDigestDetector();
        Signature s = signature();
        d.recordAccess(s, "sha256-rsa", Thread.currentThread());
        Thread t2 = new Thread(() -> d.recordAccess(s, "sha256-rsa", Thread.currentThread()));
        t2.start();
        t2.join();
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("sha256-rsa"));
        assertTrue(d.analyze().violations.get(0).contains("Signature"));
    }

    @Test
    void testReportToStringContainsAllJcaFixHints() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        Cipher c = cipher();
        Mac m = mac();
        Signature sig = signature();

        d.recordAccess(md, "md", Thread.currentThread());
        d.recordAccess(c, "c", Thread.currentThread());
        d.recordAccess(m, "m", Thread.currentThread());
        d.recordAccess(sig, "sig", Thread.currentThread());

        Thread t2 = new Thread(() -> {
            d.recordAccess(md, "md", Thread.currentThread());
            d.recordAccess(c, "c", Thread.currentThread());
            d.recordAccess(m, "m", Thread.currentThread());
            d.recordAccess(sig, "sig", Thread.currentThread());
        });
        t2.start();
        t2.join();

        String s = d.analyze().toString();
        assertTrue(s.contains("SHARED MESSAGE DIGEST"));
        assertTrue(s.contains("[MessageDigest]"));
        assertTrue(s.contains("[Cipher]"));
        assertTrue(s.contains("[Mac]"));
        assertTrue(s.contains("[Signature]"));
    }

    @Test
    void testSharedCryptographyDetectorAlias() {
        AsyncTestConfig cfg = AsyncTestConfig.builder().detectSharedMessageDigest(true).build();
        AsyncTestContext ctx = new AsyncTestContext(cfg);
        AsyncTestContext.install(ctx);
        try {
            var d = AsyncTestContext.sharedCryptographyDetector();
            assertNotNull(d);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    void testRepeatedAccessSameInstanceProducesSingleViolation() throws Exception {
        // Exercises the hot-path lookup short-circuit: repeated recordAccess on
        // the same instance must not double-count or duplicate violations.
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        // Many repeated calls on main thread (fast-path).
        for (int i = 0; i < 1_000; i++) {
            d.recordAccess(md, "sha-hot", Thread.currentThread());
        }
        Thread t2 = new Thread(() -> {
            for (int i = 0; i < 1_000; i++) {
                d.recordAccess(md, "sha-hot", Thread.currentThread());
            }
        });
        t2.start();
        t2.join();

        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertEquals(1, report.violations.size(), "Repeated access must not duplicate violations");
        assertTrue(report.violations.get(0).contains("sha-hot"));
        assertTrue(report.violations.get(0).contains("2 threads"));
    }

    @Test
    void testReportEmitsStructuredViolation() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, "sha-struct", Thread.currentThread());
        Thread t = new Thread(() -> d.recordAccess(md, "sha-struct", Thread.currentThread()));
        t.start();
        t.join();

        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size());
        var v = report.structuredViolations.get(0);
        assertEquals("SharedMessageDigest", v.detector());
        assertEquals(se.deversity.asynctest.diagnostics.IssueSeverity.HIGH, v.severity());
        assertTrue(v.message().contains("sha-struct"));
        assertEquals("MessageDigest", v.attributes().get("type"));
        assertEquals(2, v.attributes().get("threads"));
        assertNotNull(v.when());
    }

    @Test
    void testReportIncludesSourceLineAttribution() throws Exception {
        // Two distinct call sites on the same instance from two threads. The
        // captured Set<Site> should dedupe by (class, line) and surface both
        // sites in the toString().
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, "sha-attr", Thread.currentThread()); // site A
        Thread t = new Thread(() -> d.recordAccess(md, "sha-attr", Thread.currentThread())); // site B
        t.start();
        t.join();

        String msg = d.analyze().violations.get(0);
        // The report mentions "Access sites:" once the attribution block fires.
        assertTrue(msg.contains("Access sites:"),
                "Violation must include source-line attribution; got: " + msg);
        assertTrue(msg.contains("SharedMessageDigestDetectorTest"),
                "Site should name the user-code test class, not framework internals: " + msg);
    }

    @Test
    void testLabelFallbackOnlyEvaluatedOnFirstAccess() {
        // When name is null on first call, the fallback label is captured.
        // Subsequent calls with a different name MUST NOT mutate the stored label
        // (label is fixed at first registration).
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        d.recordAccess(md, null, Thread.currentThread());
        d.recordAccess(md, "renamed", new Thread("worker-x"));
        // Trigger the violation (need >1 thread)
        Thread t = new Thread(() -> d.recordAccess(md, "ignored", Thread.currentThread()));
        t.start();
        try { t.join(); } catch (InterruptedException ignored) {}

        String msg = d.analyze().violations.get(0);
        // First-access fallback label has form "MessageDigest$Delegate@<hash>" or similar
        assertFalse(msg.contains("renamed"), "Label captured on first access must be sticky");
    }

    // ---- Sharing is judged within one invocation round ----------------------------------------
    //
    // The runner orders rounds: the previous round's workers have all finished before the next
    // round's are submitted. Two threads that each used an instance in a different round never
    // overlapped, and with virtual threads (the default) every body execution is a fresh thread,
    // so counting threads across the whole run reported a digest no two threads ever held at
    // once. These drive the detector through an installed context, the way a run does.

    private static AsyncTestContext digestContext() {
        return new AsyncTestContext(AsyncTestConfig.builder().detectSharedMessageDigest(true).build());
    }

    private static SharedMessageDigestDetector detectorOf(AsyncTestContext ctx) {
        AsyncTestContext.install(ctx);
        try {
            return AsyncTestContext.sharedMessageDigestDetector();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** Starts one worker per body, each with {@code ctx} installed, and waits for all of them. */
    private static void runWorkers(AsyncTestContext ctx, Runnable... bodies) throws InterruptedException {
        Thread[] workers = new Thread[bodies.length];
        for (int i = 0; i < bodies.length; i++) {
            Runnable body = bodies[i];
            workers[i] = new Thread(() -> {
                AsyncTestContext.install(ctx);
                try {
                    body.run();
                } finally {
                    AsyncTestContext.uninstall();
                }
            }, "worker-" + i);
        }
        for (Thread worker : workers) {
            worker.start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
    }

    private static void use(MessageDigest md) {
        AsyncTestContext.sharedMessageDigestDetector().recordAccess(md, "sha256", Thread.currentThread());
        md.update((byte) 1);
    }

    private static Runnable together(java.util.concurrent.CyclicBarrier barrier, Runnable body) {
        return () -> {
            try {
                barrier.await();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            body.run();
        };
    }

    @Test
    void uninstallUnbindsTheSharingScope() {
        // The symmetry rule: a scope left bound would file this thread's next records under the
        // round clock of a run that has finished.
        AsyncTestContext ctx = digestContext();
        assertNull(SelfGuard.Scope.current(), "no scope outside a body execution");
        AsyncTestContext.install(ctx, 0);
        try {
            assertNotNull(SelfGuard.Scope.current());
        } finally {
            AsyncTestContext.uninstall();
        }
        assertNull(SelfGuard.Scope.current(), "uninstall() must unbind the scope");
    }

    @Test
    void oneThreadPerRoundOnAFreshThreadEachRoundIsNotSharing() throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        for (int round = 0; round < 3; round++) {
            ctx.markInvocationStart();
            runWorkers(ctx, () -> use(md));
        }

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(),
                "three rounds, one thread each, ordered by the runner: nothing overlapped; got "
                        + report.violations);
    }

    @Test
    void twoThreadsInOneRoundWithoutALockStillFire() throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, () -> use(md));
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, () -> use(md)), together(barrier, () -> use(md)));

        var report = detectorOf(ctx).analyze();
        assertTrue(report.hasIssues(), "two threads used one digest in the same round, unguarded");
        assertTrue(report.violations.get(0).contains("MessageDigest is not thread-safe"),
                report.violations.get(0));
    }

    @Test
    void theReportCountsTheThreadsOfTheRoundThatRacedNotTheRun() throws Exception {
        // #748: the verdict was per round, but "accessed from N threads" counted every thread of
        // the run, and with a fresh thread per body execution that count grows with the rounds.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, () -> use(md)), together(barrier, () -> use(md)));
        for (int round = 0; round < 2; round++) {
            ctx.markInvocationStart();
            runWorkers(ctx, () -> use(md));
        }

        var report = detectorOf(ctx).analyze();
        assertTrue(report.hasIssues(), "two threads used one digest in round one, unguarded");
        assertTrue(report.violations.get(0).contains("accessed from 2 threads"),
                "the count is round one's, not the four threads of the run: " + report.violations.get(0));
    }

    @Test
    void aDifferentLockInEachRoundIsNotInconsistentLocking() throws Exception {
        // Round one guards every access with one lock, round two with another. Within each round
        // the guarding is consistent, and nothing crosses the round boundary.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        for (Object lock : new Object[] {new Object(), new Object()}) {
            ctx.markInvocationStart();
            Runnable guarded = () -> {
                synchronized (lock) {
                    try (var held = AsyncTestContext.holdingLock(lock)) {
                        use(md);
                    }
                }
            };
            runWorkers(ctx, guarded, guarded);
        }

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(), "each round was consistently locked; got " + report.violations);
    }

    // ---- A hand-off through a queue is not sharing ---------------------------------------------
    //
    // A digest pool checked out through a BlockingQueue gives each thread the digest alone: the
    // queue holds one reference, so the next taker can only get it after the last one put it
    // back. The agent (collections=true) weaves take and put into the AgentConcurrencyUtilHooks
    // calls these make directly, so this is the event stream a woven run produces.

    /** Checks the digest out of {@code pool} through the woven hooks, uses it, and puts it back. */
    private static void checkOut(java.util.concurrent.BlockingQueue<Object> pool, int times) {
        try {
            for (int i = 0; i < times; i++) {
                MessageDigest md = (MessageDigest) se.deversity.asynctest.AgentConcurrencyUtilHooks.take(pool);
                use(md);
                se.deversity.asynctest.AgentConcurrencyUtilHooks.put(pool, md);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aPoolHandOffThroughAWovenQueueIsNotSharing() throws Exception {
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.concurrent.LinkedBlockingQueue<Object>();
        pool.put(sha256());
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, () -> checkOut(pool, 50)), together(barrier, () -> checkOut(pool, 50)));

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(),
                "each thread held the pooled digest alone between its take and its put; got "
                        + report.violations);
    }

    @Test
    void aHandOffDoesNotExcuseUseAfterReturn() throws Exception {
        // The first worker puts the digest back and keeps using the reference it still holds,
        // while the second has taken it: two owners at once, which is the defect.
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.concurrent.LinkedBlockingQueue<Object>();
        MessageDigest md = sha256();
        pool.put(md);
        var returned = new java.util.concurrent.CountDownLatch(1);
        var retaken = new java.util.concurrent.CountDownLatch(1);
        Runnable careless = () -> {
            checkOut(pool, 1);
            returned.countDown();
            await(retaken);
            use(md);
        };
        Runnable next = () -> {
            await(returned);
            try {
                MessageDigest mine = (MessageDigest) se.deversity.asynctest.AgentConcurrencyUtilHooks.take(pool);
                use(mine);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            retaken.countDown();
        };
        ctx.markInvocationStart();
        runWorkers(ctx, careless, next);

        var report = detectorOf(ctx).analyze();
        assertTrue(report.hasIssues(), "the digest was used by its old owner after the new one took it");
    }

    @Test
    void aDeclaredHandOffIsNotSharing() throws Exception {
        // The non-agent route: a checkout the weaver never sees, declared by the taker.
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.concurrent.Semaphore(1);
        MessageDigest md = sha256();
        Runnable body = () -> {
            for (int i = 0; i < 50; i++) {
                pool.acquireUninterruptibly();
                try {
                    AsyncTestContext.ownershipTaken(md);
                    use(md);
                } finally {
                    pool.release();
                }
            }
        };
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, body), together(barrier, body));

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(), "each checkout was declared; got " + report.violations);
    }

    @Test
    void concurrentUseWithoutAHandOffStillFiresNextToAPool() throws Exception {
        // One digest goes through the pool, a second is simply shared: only the second fires.
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.concurrent.LinkedBlockingQueue<Object>();
        pool.put(sha256());
        MessageDigest shared = sha256();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        Runnable body = together(barrier, () -> {
            checkOut(pool, 20);
            AsyncTestContext.sharedMessageDigestDetector().recordAccess(shared, "shared", Thread.currentThread());
        });
        ctx.markInvocationStart();
        runWorkers(ctx, body, body);

        var report = detectorOf(ctx).analyze();
        assertEquals(1, report.violations.size(), report.violations.toString());
        assertTrue(report.violations.get(0).contains("'shared'"), report.violations.get(0));
    }

    // ---- A pool of holders (#747) --------------------------------------------------------------
    //
    // The pool hands out a wrapper around the digest. The woven take names the wrapper, while the
    // detector tracks the digest inside it, so the digest's take counter never moves. A queue
    // whose take is also a happens-before edge (a BlockingQueue) still orders one owner's uses
    // after the last one's; a plain deque under the pool's own lock does not, because the model
    // takes no edge from a monitor. For that shape the taker declares the checkout of what it
    // uses, AsyncTestContext.ownershipTaken(holder.md), right after the take.

    /** A pooled wrapper around one digest, the shape the pool hands out. */
    private static final class DigestHolder {
        final MessageDigest md;

        DigestHolder(MessageDigest md) {
            this.md = md;
        }
    }

    /** Takes a holder out of {@code pool} through the woven hook, under the pool's monitor. */
    private static DigestHolder pollHolder(java.util.ArrayDeque<Object> pool) {
        synchronized (pool) {
            return (DigestHolder) se.deversity.asynctest.AgentCollectionHooks.queuePoll(pool);
        }
    }

    private static void returnHolder(java.util.ArrayDeque<Object> pool, DigestHolder holder) {
        synchronized (pool) {
            se.deversity.asynctest.AgentCollectionHooks.queueOffer(pool, holder);
        }
    }

    /**
     * Checks a holder out of {@code pool} {@code times} times, uses its digest and puts it back,
     * spinning while the pool is empty, and declares each checkout when {@code declare} says so.
     */
    private static void checkOutHolder(java.util.ArrayDeque<Object> pool, int times, boolean declare) {
        for (int i = 0; i < times; i++) {
            DigestHolder holder;
            while ((holder = pollHolder(pool)) == null) {
                Thread.onSpinWait();
            }
            if (declare) {
                AsyncTestContext.ownershipTaken(holder.md);
            }
            use(holder.md);
            returnHolder(pool, holder);
        }
    }

    @Test
    void aPoolOfHoldersThroughAWovenBlockingQueueIsNotSharing() throws Exception {
        // The take is a happens-before edge, so each owner's uses are ordered after the last's.
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.concurrent.LinkedBlockingQueue<Object>();
        pool.put(new DigestHolder(sha256()));
        Runnable body = () -> {
            try {
                for (int i = 0; i < 50; i++) {
                    DigestHolder holder =
                            (DigestHolder) se.deversity.asynctest.AgentConcurrencyUtilHooks.take(pool);
                    use(holder.md);
                    se.deversity.asynctest.AgentConcurrencyUtilHooks.put(pool, holder);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, body), together(barrier, body));

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(),
                "the queue ordered each take after the previous put; got " + report.violations);
    }

    @Test
    void anUndeclaredPoolOfHoldersBehindALockIsStillReported() throws Exception {
        // The open half of #747: correct pool use, reported, because nothing the detector sees
        // hands the digest over. Propagating a take to the tracked instances a holder reaches
        // would silence it; until then this pins the gap, and the test below is the way out.
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.ArrayDeque<Object>();
        pool.add(new DigestHolder(sha256()));
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, () -> checkOutHolder(pool, 50, false)),
                together(barrier, () -> checkOutHolder(pool, 50, false)));

        assertTrue(detectorOf(ctx).analyze().hasIssues(),
                "the take named the holder and the model takes no edge from the pool's monitor");
    }

    @Test
    void aPoolOfHoldersBehindALockIsNotSharingOnceTheTakerDeclaresTheDigest() throws Exception {
        AsyncTestContext ctx = digestContext();
        var pool = new java.util.ArrayDeque<Object>();
        pool.add(new DigestHolder(sha256()));
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        runWorkers(ctx, together(barrier, () -> checkOutHolder(pool, 50, true)),
                together(barrier, () -> checkOutHolder(pool, 50, true)));

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(),
                "each taker declared the digest its holder wraps; got " + report.violations);
    }

    @Test
    void aDeclaredCheckoutDoesNotHideTwoHoldersWrappingOneDigest() throws Exception {
        // Each thread takes its own holder and declares its digest, but both holders wrap the
        // same one, so both threads own it at once: the second declaration starts a new owner
        // while the first thread is still using it.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var pool = new java.util.ArrayDeque<Object>();
        pool.add(new DigestHolder(md));
        pool.add(new DigestHolder(md));
        var bothDeclared = new java.util.concurrent.CyclicBarrier(2);
        Runnable body = () -> {
            DigestHolder holder = pollHolder(pool);
            AsyncTestContext.ownershipTaken(holder.md);
            together(bothDeclared, () -> {
                for (int i = 0; i < 20; i++) {
                    use(holder.md);
                }
            }).run();
            returnHolder(pool, holder);
        };
        ctx.markInvocationStart();
        runWorkers(ctx, body, body);

        assertTrue(detectorOf(ctx).analyze().hasIssues(),
                "two holders handed the same digest to two threads at once");
    }

    // ---- An ordering the happens-before model sees is not sharing -----------------------------
    //
    // Two threads in one round that never overlapped because the program ordered them: one used
    // the digest and counted a latch down, the other awaited it and then used the digest; or a
    // parent used it, started a child that used it, and joined the child before using it again.
    // The model learns those edges from the manual HappensBefore calls or from the agent's hook
    // methods, which these call directly the way a woven call site does. Each case has a twin
    // whose edge the model never saw, which must keep its finding, and genuinely concurrent use
    // next to an edge still reports.

    /** A uses the digest and hands over through a latch; B waits for it and uses the digest. */
    private static boolean latchHandOffReported(boolean declared, boolean woven) throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        Runnable first = () -> {
            use(md);
            if (woven) {
                se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver);
                return;
            }
            if (declared) {
                HappensBefore.release(handedOver);
            }
            handedOver.countDown();
        };
        Runnable second = () -> {
            try {
                if (woven) {
                    se.deversity.asynctest.AgentConcurrencyUtilHooks.await(handedOver);
                } else {
                    handedOver.await();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            if (declared) {
                HappensBefore.acquire(handedOver);
            }
            use(md);
        };
        ctx.markInvocationStart();
        runWorkers(ctx, first, second);
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void aHandOffDeclaredToTheOrderingModelIsNotSharing() throws Exception {
        assertFalse(latchHandOffReported(true, false),
                "release before the countDown, acquire after the await: the second use is ordered"
                        + " after the first");
        assertTrue(latchHandOffReported(false, false),
                "the same hand-off with nothing told to the model keeps its finding");
    }

    @Test
    void aWovenLatchHandOffIsNotSharing() throws Exception {
        assertFalse(latchHandOffReported(false, true),
                "the woven countDown and await are the edge; nothing is declared by hand");
    }

    /** The parent uses the digest, starts a child that uses it, joins it, and uses it again. */
    private static boolean startJoinReported(boolean woven) throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        ctx.markInvocationStart();
        Thread child = new Thread(() -> {
            AsyncTestContext.install(ctx);
            try {
                use(md);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "child");
        AsyncTestContext.install(ctx);
        try {
            use(md);
            if (woven) {
                se.deversity.asynctest.AgentThreadHooks.threadStart(child);
                se.deversity.asynctest.AgentThreadHooks.threadJoin(child);
            } else {
                child.start();
                child.join();
            }
            use(md);
        } finally {
            AsyncTestContext.uninstall();
        }
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void aWovenStartAndJoinOrderTheChildBetweenTheParentsUses() throws Exception {
        assertFalse(startJoinReported(true), "start and join are the lifecycle's two edges");
        assertTrue(startJoinReported(false), "the unwoven twin: nothing told the model");
    }

    @Test
    void siblingsStartedByOneParentStillShare() throws Exception {
        // Both children are ordered after the parent, and neither after the other.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        ctx.markInvocationStart();
        Thread[] children = new Thread[2];
        for (int i = 0; i < children.length; i++) {
            children[i] = new Thread(() -> {
                AsyncTestContext.install(ctx);
                try {
                    together(barrier, () -> use(md)).run();
                } finally {
                    AsyncTestContext.uninstall();
                }
            }, "sibling-" + i);
        }
        for (Thread child : children) {
            se.deversity.asynctest.AgentThreadHooks.threadStart(child);
        }
        for (Thread child : children) {
            se.deversity.asynctest.AgentThreadHooks.threadJoin(child);
        }

        assertTrue(detectorOf(ctx).analyze().hasIssues(),
                "two siblings used the digest at once; a common parent orders neither");
    }

    @Test
    void concurrentUseAfterAHandOffStillFires() throws Exception {
        // The hand-off orders B's first use after A's first, and then both use the digest at once.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        Runnable first = () -> {
            use(md);
            se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver);
            together(barrier, () -> use(md)).run();
        };
        Runnable second = () -> {
            try {
                se.deversity.asynctest.AgentConcurrencyUtilHooks.await(handedOver);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            use(md);
            together(barrier, () -> use(md)).run();
        };
        ctx.markInvocationStart();
        runWorkers(ctx, first, second);

        assertTrue(detectorOf(ctx).analyze().hasIssues(),
                "an edge orders the accesses before it, not the concurrent ones after it");
    }

    // ---- The lockset starts again at an ordered hand-off (#746) --------------------------------
    //
    // A sets the digest up with no lock and hands it on through a latch; from then on every use
    // is under the digest's own monitor. The lockset over the whole window is empty, because A
    // held nothing, but A's accesses are ordered before every later one, so no later access can
    // overlap them. Starting a fresh lockset at the hand-off is sound only while every later
    // access is ordered after it; one that is not may overlap A's unlocked use and still counts.

    /** Uses {@code md} under its own monitor, which the lockset sees with no declaration. */
    private static void useGuarded(MessageDigest md) {
        synchronized (md) {
            use(md);
        }
    }

    /** A uses the digest unlocked and counts {@code handedOver} down through the woven hook. */
    private static Runnable setUpAndHandOver(MessageDigest md, java.util.concurrent.CountDownLatch handedOver) {
        return () -> {
            use(md);
            se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver);
        };
    }

    /** Waits for {@code handedOver} through the woven hook, which is the edge the model sees. */
    private static void awaitWoven(java.util.concurrent.CountDownLatch handedOver) {
        try {
            se.deversity.asynctest.AgentConcurrencyUtilHooks.await(handedOver);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void guardedUseAfterAnOrderedHandOffIsNotSharing() throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        Runnable guardedAfter = () -> {
            awaitWoven(handedOver);
            together(barrier, () -> useGuarded(md)).run();
        };
        ctx.markInvocationStart();
        runWorkers(ctx, setUpAndHandOver(md, handedOver), guardedAfter, guardedAfter);

        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(),
                "every access after the hand-off was guarded, and the unlocked one is ordered before"
                        + " all of them; got " + report.violations);
    }

    @Test
    void aGuardedUseNotOrderedAfterTheHandOffStillFires() throws Exception {
        // B takes over through the woven latch and uses the digest guarded. C also uses it guarded,
        // but reaches it through an edge the model never saw, so nothing orders C after A's
        // unlocked use: that pair may overlap, and the hand-off must not excuse it.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var unseen = new java.util.concurrent.CountDownLatch(1);
        Runnable b = () -> {
            awaitWoven(handedOver);
            useGuarded(md);
            unseen.countDown();
        };
        Runnable c = () -> {
            await(unseen);
            useGuarded(md);
        };
        ctx.markInvocationStart();
        runWorkers(ctx, setUpAndHandOver(md, handedOver), b, c);

        assertTrue(detectorOf(ctx).analyze().hasIssues(),
                "C's guarded use is not ordered after A's unlocked one");
    }

    @Test
    void anUnguardedUseAfterAnOrderedHandOffStillFires() throws Exception {
        // Both successors are ordered after A, and they overlap each other with one unguarded.
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        Runnable guarded = () -> {
            awaitWoven(handedOver);
            together(barrier, () -> useGuarded(md)).run();
        };
        Runnable careless = () -> {
            awaitWoven(handedOver);
            together(barrier, () -> use(md)).run();
        };
        ctx.markInvocationStart();
        runWorkers(ctx, setUpAndHandOver(md, handedOver), guarded, careless);

        assertTrue(detectorOf(ctx).analyze().hasIssues(),
                "the lockset restarts at the hand-off, and an unguarded use after it empties it again");
    }

    // ---- A late use falls back one hand-off at a time (#792) -----------------------------------
    //
    // Owner 0 sets the digest up unlocked and hands it on through a woven latch; owners 1 to n
    // take it in turn the same way. A late thread is ordered after one owner's hand-off only,
    // through that owner's latch, and runs once the last owner is done, through a latch the model
    // never sees. It may overlap the owners after the one it is ordered after, and nothing before
    // them, so only their locks count against it. Falling back to the whole window instead
    // reported owner 0's unlocked set-up, which every access after it is ordered after.

    /**
     * {@return whether the chain of owners reports}
     *
     * @param owners      how many owners follow the unlocked one
     * @param unguarded   the owner, 1 to {@code owners}, that uses the digest unlocked, 0 for none
     * @param after       the owner whose hand-off the late thread is ordered after, -1 for none
     * @param lateGuarded whether the late thread holds the digest's monitor
     */
    private static boolean chainReported(int owners, int unguarded, int after, boolean lateGuarded)
            throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch[owners + 1];
        for (int i = 0; i <= owners; i++) {
            handedOver[i] = new java.util.concurrent.CountDownLatch(1);
        }
        var lastDone = new java.util.concurrent.CountDownLatch(1);
        Runnable[] bodies = new Runnable[owners + 2];
        bodies[0] = setUpAndHandOver(md, handedOver[0]);
        for (int i = 1; i <= owners; i++) {
            int owner = i;
            bodies[owner] = () -> {
                awaitWoven(handedOver[owner - 1]);
                if (owner == unguarded) {
                    use(md);
                } else {
                    useGuarded(md);
                }
                se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver[owner]);
                if (owner == owners) {
                    lastDone.countDown();
                }
            };
        }
        bodies[owners + 1] = () -> {
            if (after >= 0) {
                awaitWoven(handedOver[after]);
            }
            await(lastDone);
            if (lateGuarded) {
                useGuarded(md);
            } else {
                use(md);
            }
        };
        ctx.markInvocationStart();
        runWorkers(ctx, bodies);
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void aGuardedUseOrderedAfterAnEarlierHandOffOnlyIsNotSharing() throws Exception {
        assertFalse(chainReported(2, 0, 0, true),
                "the late use is ordered after the unlocked set-up and may overlap only guarded uses");
    }

    @Test
    void aGuardedUseThatMayOverlapAnUnguardedOwnerInTheChainStillFires() throws Exception {
        assertTrue(chainReported(2, 1, 0, true),
                "the late use is not ordered after owner 1, which used the digest unlocked");
    }

    @Test
    void anUnguardedUseOrderedAfterAnEarlierHandOffOnlyStillFires() throws Exception {
        assertTrue(chainReported(2, 0, 0, false),
                "the late use holds no lock and may overlap owners 1 and 2");
    }

    @Test
    void aChainLongerThanTheHandOffsKeptFallsBackSoundly() throws Exception {
        // More hand-offs than one window keeps apart. The first is kept, so a late use ordered
        // after it alone is still judged precisely; a later one is dropped only once it no longer
        // changes what a late use falls back to, never so as to drop an owner it may overlap.
        assertFalse(chainReported(12, 0, 0, true),
                "the late use is ordered after the unlocked set-up and may overlap only guarded uses");
        assertTrue(chainReported(12, 10, 8, true),
                "the late use is not ordered after owner 10, which used the digest unlocked");
    }

    @Test
    void aGuardedUseOrderedAfterAHandOffPastTheEighthIsJudgedFromIt() throws Exception {
        // #821: owner 8 uses the digest unlocked, and the late use is ordered after owner 9's
        // hand-off, so after owner 8 as well. Only the guarded owners 10 to 12 may overlap it.
        // With the ninth hand-off merged into the eighth, the late use fell back to owner 7's
        // hand-off and reported owner 8's unlocked use, which it is ordered after.
        assertFalse(chainReported(12, 8, 9, true),
                "the late use is ordered after owner 8's unlocked use and may overlap only guarded uses");
        assertFalse(chainReported(40, 30, 31, true),
                "the same far down a chain several times longer than the hand-offs kept");
    }

    @Test
    void aLateUseThatMayOverlapAnOwnerPastTheEighthStillFires() throws Exception {
        assertTrue(chainReported(12, 10, 9, true),
                "the late use is not ordered after owner 10, which used the digest unlocked");
        assertTrue(chainReported(40, 32, 31, true),
                "the late use is not ordered after owner 32, which used the digest unlocked");
        assertTrue(chainReported(12, 0, 9, false),
                "the late use holds no lock and may overlap owners 10 to 12");
        assertTrue(chainReported(12, 0, -1, false),
                "the late use is ordered after no hand-off and holds no lock");
        assertTrue(chainReported(12, 0, -1, true),
                "the late use is ordered after no hand-off, so it may overlap the unlocked set-up");
    }

    // ---- A chain in which every hand-off matters (#830) ----------------------------------------
    //
    // A hand-off is kept apart only while a fallback gains something from it: the owners after it
    // hold a lock the owner before it did not, or it keeps a write out. So eight hand-offs that all
    // matter need an owner holding seven declared locks, one more per owner down the chain: owners
    // 0 and 1 hold none, owner k holds the first k - 1, up to all seven from owner 8 on. Past that,
    // a new hand-off absorbed the one before it, and a late use ordered after the absorbed one fell
    // back one further, onto an owner holding one lock fewer.

    /**
     * {@return whether a chain of ten owners holding more declared locks each reports a late use
     * under one of those locks}
     *
     * @param after    the owner whose hand-off the late thread is ordered after, -1 for none
     * @param lateLock the index of the one declared lock the late thread holds, -1 for none
     */
    private static boolean nestedLocksChainReported(int after, int lateLock) throws Exception {
        final int owners = 9;
        Object[] locks = new Object[7];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch[owners + 1];
        for (int i = 0; i <= owners; i++) {
            handedOver[i] = new java.util.concurrent.CountDownLatch(1);
        }
        var lastDone = new java.util.concurrent.CountDownLatch(1);
        Runnable[] bodies = new Runnable[owners + 2];
        bodies[0] = setUpAndHandOver(md, handedOver[0]);
        for (int i = 1; i <= owners; i++) {
            int owner = i;
            bodies[owner] = () -> {
                awaitWoven(handedOver[owner - 1]);
                useUnder(md, locks, 0, Math.max(0, Math.min(owner, 8) - 1));
                se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver[owner]);
                if (owner == owners) {
                    lastDone.countDown();
                }
            };
        }
        bodies[owners + 1] = () -> {
            if (after >= 0) {
                awaitWoven(handedOver[after]);
            }
            await(lastDone);
            if (lateLock >= 0) {
                useUnder(md, locks, lateLock, lateLock + 1);
            } else {
                use(md);
            }
        };
        ctx.markInvocationStart();
        runWorkers(ctx, bodies);
        return detectorOf(ctx).analyze().hasIssues();
    }

    /** Uses {@code md} holding {@code locks[from]} to {@code locks[to - 1]}, each declared. */
    private static void useUnder(MessageDigest md, Object[] locks, int from, int to) {
        if (from >= to) {
            use(md);
            return;
        }
        synchronized (locks[from]) {
            try (var held = AsyncTestContext.holdingLock(locks[from])) {
                useUnder(md, locks, from + 1, to);
            }
        }
    }

    @Test
    void aGuardedUseOrderedAfterAHandOffInAChainThatAllMattersIsJudgedFromIt() throws Exception {
        // The late use holds the seventh lock and is ordered after owner 7's hand-off, so it may
        // overlap owners 8 and 9 only, both of which hold that lock. Absorbed into owner 8's
        // hand-off, owner 7's fell back to owner 6's and brought in owner 7, which never held it.
        assertFalse(nestedLocksChainReported(7, 6),
                "the late use is ordered after owner 7, and owners 8 and 9 held the lock it holds");
    }

    @Test
    void aLateUseThatMayOverlapAnOwnerWithoutItsLockInAChainThatAllMattersStillFires()
            throws Exception {
        assertTrue(nestedLocksChainReported(6, 6),
                "the late use is not ordered after owner 7, which never held the seventh lock");
        assertTrue(nestedLocksChainReported(7, -1),
                "the late use holds no lock and may overlap owners 8 and 9");
        assertTrue(nestedLocksChainReported(-1, 6),
                "the late use is ordered after no hand-off, so it may overlap the unlocked set-up");
    }

    // ---- A use recorded for another thread carries no clock (#792) -----------------------------
    //
    // The recording API names the thread an access is attributed to, and the caller need not be
    // that thread. The caller's clock says nothing about the attributed thread, and that thread's
    // clock at the access is not available: read later, it may already know an edge made after
    // the access, which would order the access after something it raced with. So such an access
    // carries no clock, never takes the digest over, and the unlocked set-up before it still
    // counts. The same use recorded for the caller itself takes over.

    private static boolean attributedHandOffReported(boolean attributedToCaller) throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        Thread elsewhere = new Thread(() -> { }, "attributed");
        Runnable successor = () -> {
            awaitWoven(handedOver);
            synchronized (md) {
                AsyncTestContext.sharedMessageDigestDetector().recordAccess(md, "sha256",
                        attributedToCaller ? Thread.currentThread() : elsewhere);
                md.update((byte) 1);
            }
        };
        ctx.markInvocationStart();
        runWorkers(ctx, setUpAndHandOver(md, handedOver), successor);
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void aUseRecordedForAnotherThreadNeverTakesTheDigestOver() throws Exception {
        assertTrue(attributedHandOffReported(false),
                "a use recorded for another thread has no clock, so the hand-off is not seen");
        assertFalse(attributedHandOffReported(true),
                "the same use recorded for the caller is ordered after the set-up and takes over");
    }

    // ---- An owner whose clock dropped the hand-off before it (#821) ----------------------------
    //
    // A clock keeps at most HappensBefore.MAX_ENTRIES threads and drops ended threads first, lowest
    // ids first (#1172), and A has ended by then. B takes the digest over from A's unlocked
    // set-up, then learns of more threads than that, all started after A, so its clock no longer
    // knows A. B's next use is still ordered after the hand-off, by program order after the use
    // that took over. Checked against B's clock instead,
    // it fell back to the whole window while the digest was unshared, and a guarded use by C,
    // ordered after A's hand-off but not after B, then reported A's set-up.

    /** Starts more threads than a clock keeps, each releasing one object, and acquires it. */
    static void learnOfMoreThreadsThanAClockKeeps() {
        Object crowd = new Object();
        Thread[] threads = new Thread[HappensBefore.MAX_ENTRIES + 8];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> HappensBefore.release(crowd), "crowd-" + i);
            threads[i].start();
        }
        try {
            for (Thread thread : threads) {
                thread.join();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        HappensBefore.acquire(crowd);
    }

    private static boolean droppedClockReported(boolean lateGuarded) throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var ownerDone = new java.util.concurrent.CountDownLatch(1);
        var setUpThread = new java.util.concurrent.atomic.AtomicLong();
        var forgotSetUp = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable setUp = setUpAndHandOver(md, handedOver);
        Runnable a = () -> {
            setUpThread.set(Thread.currentThread().threadId());
            setUp.run();
        };
        Runnable b = () -> {
            awaitWoven(handedOver);
            useGuarded(md);
            learnOfMoreThreadsThanAClockKeeps();
            forgotSetUp.set(HappensBefore.current().countOf(setUpThread.get()) == 0);
            useGuarded(md);
            ownerDone.countDown();
        };
        Runnable c = () -> {
            awaitWoven(handedOver);
            await(ownerDone);
            if (lateGuarded) {
                useGuarded(md);
            } else {
                use(md);
            }
        };
        ctx.markInvocationStart();
        runWorkers(ctx, a, b, c);
        assertTrue(forgotSetUp.get(), "precondition: the owner's clock dropped the set-up thread");
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void anOwnerWhoseClockDroppedTheHandOffStillJudgesFromIt() throws Exception {
        assertFalse(droppedClockReported(true),
                "C is ordered after A's unlocked set-up and may overlap only B's guarded uses");
    }

    @Test
    void anUnguardedUseNextToAnOwnerWhoseClockDroppedTheHandOffStillFires() throws Exception {
        assertTrue(droppedClockReported(false),
                "C holds no lock and may overlap B");
    }

    // ---- A non-owner whose clock dropped the hand-off (#830) -----------------------------------
    //
    // The owner's shortcut above rests on program order: its own access follows the one with which
    // it took the digest over. A thread that never owned it has no such access, and its clock is
    // the only record that it is ordered after the hand-off. Once that clock has dropped the
    // previous owner, nothing left says so, and C falls back to the whole window and reports A's
    // unlocked set-up beside B's and its own guarded uses. Known conservative, and pinned so a
    // change to it is deliberate: only a clock that keeps more threads would find the edge again.

    private static boolean nonOwnerDroppedClockReported(boolean crowd) throws Exception {
        AsyncTestContext ctx = digestContext();
        MessageDigest md = sha256();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var ownerUsed = new java.util.concurrent.CountDownLatch(1);
        var setUpThread = new java.util.concurrent.atomic.AtomicLong();
        var forgotSetUp = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable setUp = setUpAndHandOver(md, handedOver);
        Runnable a = () -> {
            setUpThread.set(Thread.currentThread().threadId());
            setUp.run();
        };
        Runnable b = () -> {
            awaitWoven(handedOver);
            useGuarded(md);
            ownerUsed.countDown();
        };
        Runnable c = () -> {
            awaitWoven(handedOver);
            if (crowd) {
                learnOfMoreThreadsThanAClockKeeps();
            }
            forgotSetUp.set(HappensBefore.current().countOf(setUpThread.get()) == 0);
            await(ownerUsed);
            useGuarded(md);
        };
        ctx.markInvocationStart();
        runWorkers(ctx, a, b, c);
        assertEquals(crowd, forgotSetUp.get(),
                "precondition: C's clock dropped the set-up thread exactly when it met the crowd");
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void aGuardedNonOwnerOrderedAfterTheHandOffIsNotSharing() throws Exception {
        assertFalse(nonOwnerDroppedClockReported(false),
                "C is ordered after A's unlocked set-up and may overlap only B's guarded use");
    }

    @Test
    void aNonOwnerWhoseClockDroppedTheHandOffFallsBackToTheWholeWindow() throws Exception {
        assertTrue(nonOwnerDroppedClockReported(true),
                "conservative: C's clock no longer shows that it follows A's set-up");
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * #849: every access walked the stack for its call site, 1,152 bytes, although a loop on one
     * line contributes a single site to the report.
     */
    @Test
    void recordingATrackedDigestAllocatesNothingPerAccess() throws InterruptedException {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();

        long bytes = RecordPathAllocation.measuredBytes(() -> {
            synchronized (md) {
                d.recordAccess(md, "sha256", Thread.currentThread());
            }
        });

        assertTrue(bytes < RecordPathAllocation.CEILING, "recording a digest the detector "
                + "already tracks allocated " + bytes + " bytes over "
                + RecordPathAllocation.MEASURED_CALLS + " accesses; the call site is walked again");
    }

    private static void recordAtSiteA(SharedMessageDigestDetector d, MessageDigest md) {
        d.recordAccess(md, "sha-sites", Thread.currentThread());
    }

    private static void recordAtSiteB(SharedMessageDigestDetector d, MessageDigest md) {
        d.recordAccess(md, "sha-sites", Thread.currentThread());
    }

    private static java.util.Set<String> reportedSiteMethods(SharedMessageDigestDetector d) {
        var violations = d.analyze().structuredViolations;
        assertEquals(1, violations.size(), "precondition: the shared digest is reported");
        var methods = new java.util.TreeSet<String>();
        for (SiteCapture.Site site : violations.get(0).sites()) {
            methods.add(site.methodName());
        }
        return methods;
    }

    @Test
    void eachThreadsFirstCallSiteIsReported() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        recordAtSiteA(d, md);
        Thread t = new Thread(() -> recordAtSiteB(d, md));
        t.start();
        t.join();

        assertEquals(java.util.Set.of("recordAtSiteA", "recordAtSiteB"), reportedSiteMethods(d),
                "a thread that first used the digest at another line names that line too");
    }

    /**
     * #849: the site of a thread's first access is the one the report names for that thread. A
     * later line on the same thread is not walked for, because the walk costs 1,152 bytes on every
     * access of the threads under observation; the first site already points at the instance.
     */
    @Test
    void aThreadsLaterCallSitesAreNotWalked() throws Exception {
        var d = new SharedMessageDigestDetector();
        MessageDigest md = sha256();
        recordAtSiteA(d, md);
        recordAtSiteB(d, md);
        Thread t = new Thread(() -> {
            recordAtSiteA(d, md);
            recordAtSiteB(d, md);
        });
        t.start();
        t.join();

        assertEquals(java.util.Set.of("recordAtSiteA"), reportedSiteMethods(d),
                "only the site of each thread's first access is captured");
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        SharedMessageDigestDetector d = new SharedMessageDigestDetector();
        AbstractInstanceDetectorTest.assertNotRetained(Object::new, m -> d.recordAccess(m, null, Thread.currentThread()));
    }

    /**
     * #1499: a declared take on a pool thread, which has the run's scope only as a loan. The take
     * asked for the worker-bound scope alone, found none, and counted no hand-off, so two pool
     * threads taking one digest in turn read as sharing it.
     */
    @Test
    void aDeclaredHandOffOnALentPoolThreadIsNotSharing() throws Exception {
        assertFalse(digestTakenInTurnOnLentThreads(true).hasIssues(),
                "each checkout on the pool threads was declared");
    }

    @Test
    void anUndeclaredCheckoutOnALentPoolThreadStillFires() throws Exception {
        assertTrue(digestTakenInTurnOnLentThreads(false).hasIssues(),
                "with no take declared, the two pool threads simply share the digest");
    }

    private static SharedMessageDigestDetector.SharedMessageDigestReport digestTakenInTurnOnLentThreads(
            boolean declareTakes) throws Exception {
        SharedMessageDigestDetector detector = new SharedMessageDigestDetector();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        scope.markInvocationStart();
        var pool = new java.util.concurrent.Semaphore(1);
        MessageDigest md = sha256();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        Runnable body = () -> {
            SelfGuard.Scope.lend(scope);
            try {
                barrier.await();
                for (int i = 0; i < 50; i++) {
                    pool.acquireUninterruptibly();
                    try {
                        if (declareTakes) {
                            SelfGuard.Scope.ownershipTaken(md);
                        }
                        detector.recordAccess(md, "sha256", Thread.currentThread());
                        md.update((byte) 1);
                    } finally {
                        pool.release();
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            } finally {
                SelfGuard.Scope.lend(null);
            }
        };
        Thread first = new Thread(body, "pool-1");
        Thread second = new Thread(body, "pool-2");
        first.start();
        second.start();
        first.join();
        second.join();
        return detector.analyze();
    }
}
