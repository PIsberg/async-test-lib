package se.deversity.asynctest.agent;

import com.example.agentfixture.OverridingPoolBean;
import com.example.agentfixture.PooledAccessorBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that the agent's default mode, with no option set, sees a commons-pool2 hand-off (#2057).
 *
 * <p>{@code OwnershipTransferWeavingTest} pins the same hand-off with {@code fields=true} and
 * {@code collections=true}, where {@code FieldAccessWeaver} weaves the call sites, for calls typed by
 * the pool class; {@code PoolHookChoiceTest} pins that both weavers send an interface-typed call to
 * the same confirming hooks (#2121). The default
 * mode weaves only accessors, so a {@code JedisPool} connection changing threads was reported as
 * written by several threads with no order. The twin writes a connection after giving it back,
 * which must still fire.
 *
 * <p>Separate class because {@code selfAttach} is at-most-once per JVM and this one needs the
 * default mode.
 */
@Tag("e2e")
class DefaultModePoolHandOffTest {

    @BeforeAll
    static void attachInTheDefaultMode() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** Runs {@code work} 200 times on each of two threads with the bridge active, then analyzes. */
    private static AtomicityValidator.AtomicityReport drive(Runnable work) throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workerThreadIds = ConcurrentHashMap.newKeySet();
        CountDownLatch done = new CountDownLatch(2);
        try (TelemetryBridge bridge =
                     TelemetryBridge.activateWithFilter(validator, workerThreadIds::contains)) {
            for (int t = 0; t < 2; t++) {
                new Thread(() -> {
                    workerThreadIds.add(Thread.currentThread().threadId());
                    for (int i = 0; i < 200; i++) {
                        work.run();
                    }
                    done.countDown();
                }, "pool-worker-" + t).start();
            }
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        return validator.analyzeAtomicity();
    }

    /**
     * A barrier awaited from this unwoven class lines the two threads up, so the connection
     * changes hands between them instead of one thread finishing first, and orders nothing the
     * validator can see.
     */
    private static void await(CyclicBarrier step) {
        try {
            step.await(10, TimeUnit.SECONDS);
        } catch (Exception e) { // NOPMD - a broken step fails the run below by timing out
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a connection borrowed from a pool, used through accessors and returned is not a race")
    void borrowingFromAPoolTakesOwnershipInTheDefaultMode() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughPool();
        });

        assertFalse(report.hasIssues(),
                "returnObject hands the connection to the next borrowObject through the pool's "
                        + "idle deque, which the agent does not weave here; the default mode must "
                        + "still report the return and the borrow (#2057). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a pool that resets a returned connection in its passivate step is still a hand-off (#2141)")
    void aPassivateResetStaysInsideTheHandOff() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughResettingPool();
        });

        assertFalse(report.hasIssues(),
                "the pool writes the connection on the returning thread inside returnObject, after the "
                        + "woven call site published it and before the idle deque hands it on; that "
                        + "write is ordered before the next borrower's by the deque's lock (#2141). "
                        + "Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a keyed pool that resets a connection in its activate step is still a hand-off (#2208)")
    void anActivateResetStaysInsideTheHandOff() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughActivatingPool();
        });

        assertFalse(report.hasIssues(),
                "borrowObject calls activateObject after the idle deque handed the connection over; the "
                        + "pool calls javac's bridge, so the bridge must be woven too (#2208). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection borrowed with a Duration wait is taken in the default mode")
    void aDurationBorrowTakesOwnershipInTheDefaultMode() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughTimedBorrow();
        });

        assertFalse(report.hasIssues(),
                "borrowObject(Duration) lends the connection as borrowObject() does; the default "
                        + "mode must report the take (#2058). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection borrowed with a millisecond wait is taken in the default mode")
    void aMillisecondBorrowTakesOwnershipInTheDefaultMode() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughMillisBorrow();
        });

        assertFalse(report.hasIssues(),
                "borrowObject(long) lends the connection as borrowObject() does; the default mode "
                        + "must report the take (#2058). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection borrowed from a keyed pool, in each borrow form, is taken in the default mode (#2121)")
    void aKeyedPoolTakesOwnershipInTheDefaultMode() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughKeyedPool();
            await(step);
            bean.useThroughKeyedTimedBorrow();
            await(step);
            bean.useThroughKeyedMillisBorrow();
        });

        assertFalse(report.hasIssues(),
                "a keyed pool lends through a LinkedBlockingDeque per key; borrowObject(K), (K, Duration), "
                        + "(K, long) and returnObject(K, V) must each be woven; a shuffle the verifier "
                        + "refused would fail the bean's load with a VerifyError (#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection borrowed from a soft reference pool is taken in the default mode (#2121)")
    void aSoftReferencePoolTakesOwnershipInTheDefaultMode() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughSoftPool();
        });

        assertFalse(report.hasIssues(),
                "SoftReferenceObjectPool lends under its own monitor (#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a borrow typed by a pool subclass is taken in the default mode (#2121)")
    void aSubclassedPoolTakesOwnershipInTheDefaultMode() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            bean.useThroughSubclassedPool();
        });

        assertFalse(report.hasIssues(),
                "javac names the subclass as the owner of the call; the weaver resolves its superclass "
                        + "(#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    /**
     * Worker 0 borrows and gives back; worker 1 borrows; then both write, worker 0 to a connection
     * it no longer holds, through {@code borrow} and {@code giveBack}.
     */
    private static AtomicityValidator.AtomicityReport writeAfterGivingBack(
            java.util.function.Supplier<PooledAccessorBean.Conn> borrow,
            java.util.function.Consumer<PooledAccessorBean.Conn> giveBack) throws Exception {
        CyclicBarrier step = new CyclicBarrier(2);
        return drive(() -> {
            boolean stale = Thread.currentThread().getName().endsWith("-0");
            PooledAccessorBean.Conn conn = stale ? borrow.get() : null;
            if (stale) {
                giveBack.accept(conn);
            }
            await(step);
            if (!stale) {
                conn = borrow.get();
            }
            await(step);
            PooledAccessorBean.use(conn);
            if (!stale) {
                giveBack.accept(conn);
            }
            await(step);
        });
    }

    @Test
    @DisplayName("a connection written after it went back to a keyed pool still fires (#2121)")
    void usingAKeyedConnectionAfterReturningItIsStillReported() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowKeyed, bean::giveBackKeyed).hasIssues(),
                "the write after a keyed returnObject races the next borrower's; the keyed hand-off "
                        + "must not have quietened it");
    }

    @Test
    @DisplayName("a connection written after it went back to a soft reference pool still fires (#2121 review)")
    void usingASoftPoolConnectionAfterReturningItIsStillReported() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowSoft, bean::giveBackSoft).hasIssues(),
                "the soft pool's hand-off must not quieten a write after the return; also shows the "
                        + "bean was woven, so the quiet soft pool case above is not quiet by default");
    }

    @Test
    @DisplayName("a connection written after it went back to a subclass-typed pool still fires (#2121 review)")
    void usingASubclassedPoolConnectionAfterReturningItIsStillReported() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowSubclassed, bean::giveBackSubclassed).hasIssues(),
                "a subclass-typed hand-off must not quieten a write after the return");
    }

    @Test
    @DisplayName("a connection lent by Tomcat's repackaged pool2 is taken in the default mode (#2140)")
    void tomcatsRepackagedPoolTakesOwnership() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            PooledAccessorBean.Conn conn = bean.borrowTomcat();
            if (conn != null) {
                PooledAccessorBean.use(conn);
                bean.giveBackTomcat(conn);
            }
        });

        assertFalse(report.hasIssues(),
                "org.apache.tomcat.dbcp.pool2.impl.GenericObjectPool is commons-pool2 under another "
                        + "package, with no commons segment; its hand-off must be seen (#2140). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection written after it went back to Tomcat's repackaged pool2 still fires (#2140)")
    void usingATomcatPoolConnectionAfterReturningItIsStillReported() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowTomcat, bean::giveBackTomcat).hasIssues(),
                "the Tomcat pool's hand-off must not quieten a write after the return; also shows the "
                        + "bean was woven, so the quiet case above is not quiet by default");
    }

    @Test
    @DisplayName("a subclass that overrides borrowObject() lends with no hand-off, and its writes fire (#2121 review)")
    void anOverridingBorrowIsNoHandOff() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowShared, bean::giveBackShared).hasIssues(),
                "SharingPool's own borrowObject() hands out one object with no lock; taking its call "
                        + "for the pool's would order two threads nothing orders");
    }

    /**
     * The two workers take turns, each finishing its whole borrow, use and return before the other
     * starts: correct code through a real pool, whose lock orders the turns, and a race through one
     * that lends with no lock. The barrier that keeps the turns is in this unwoven class, so only the
     * pool calls can order them.
     */
    private static AtomicityValidator.AtomicityReport takingTurns(Runnable borrowUseAndReturn) throws Exception {
        CyclicBarrier step = new CyclicBarrier(2);
        return drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                borrowUseAndReturn.run();
            }
            await(step);
            if (!first) {
                borrowUseAndReturn.run();
            }
            await(step);
        });
    }

    @Test
    @DisplayName("a call typed by the pool class that reaches a woven override lending by itself is no hand-off (#2209)")
    void aWovenOverrideThatLendsByItselfIsNoHandOff() throws Exception {
        assertTrue(takingTurns(new OverridingPoolBean()::useLendingByItself).hasIssues(),
                "the override never calls the pool's borrowObject(), so no lock orders the two workers; "
                        + "the call site is typed GenericObjectPool and must not order them either");
    }

    @Test
    @DisplayName("a woven override that hands one loan to every caller is no hand-off, though the pool has the object on loan (#2217 review)")
    void aWovenOverrideThatSharesOneLoanIsNoHandOff() throws Exception {
        assertTrue(takingTurns(new OverridingPoolBean()::useSharingOneLoan).hasIssues(),
                "the pool lent the object once, to the first worker; nothing orders the second");
    }

    @Test
    @DisplayName("a woven override that passes the borrow on is still a hand-off, however it does (#2209)")
    void aWovenOverrideThatPassesTheBorrowOnIsAHandOff() throws Exception {
        OverridingPoolBean bean = new OverridingPoolBean();
        for (Runnable use : java.util.List.<Runnable>of(bean::usePassingOn, bean::usePassingOnToItself,
                bean::usePassingOnThroughInterface)) {
            assertSilent(takingTurns(use), "the pool's own borrowObject() ran inside the override");
        }
    }

    @Test
    @DisplayName("an override that passes the borrow on where no call site is woven is still a hand-off (#2209 review)")
    void aWovenOverrideThatPassesTheBorrowOnUnseenIsAHandOff() throws Exception {
        OverridingPoolBean bean = new OverridingPoolBean();
        assertSilent(takingTurns(bean::usePassingOnInALambda), "the super call is in a lambda's synthetic method");
        assertSilent(takingTurns(bean::usePassingOnThroughAnotherForm),
                "borrowObject(Duration) is an unwoven class's override, so that call is not taken for the pool's");
        assertSilent(takingTurns(bean::usePassingOnByReference), "a method reference is no call site");
        assertSilent(takingTurns(bean::usePassingOnThroughAHelper),
                "the helper is not woven, but the pool's own table says it lent the object (#2217)");
    }

    @Test
    @DisplayName("an override the agent did not weave keeps the hand-off of the call that reached it (#2209)")
    void anUnwovenOverrideKeepsTheHandOff() throws Exception {
        OverridingPoolBean bean = new OverridingPoolBean();
        assertSilent(takingTurns(bean::useUnwovenOverride), "nothing says whether an unwoven override passed the call on");
        assertSilent(takingTurns(bean::useAboveAnUnwovenOverride),
                "the woven override's super call reaches an unwoven one, which the weaver does not follow");
    }

    private static void assertSilent(AtomicityValidator.AtomicityReport report, String why) {
        assertFalse(report.hasIssues(), why + ". Findings: "
                + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection borrowed and returned through the ObjectPool interface is taken (#2121)")
    void anInterfaceTypedHandOffTakesOwnership() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            await(step);
            PooledAccessorBean.Conn conn = bean.borrowThroughInterface();
            if (conn != null) {
                PooledAccessorBean.use(conn);
                bean.giveBackThroughInterface(conn);
            }
            await(step);
            bean.useThroughKeyedInterface();
        });

        assertFalse(report.hasIssues(),
                "a BasicDataSource borrows through ObjectPool, an INVOKEINTERFACE call; when the pool "
                        + "behind it is a GenericObjectPool or GenericKeyedObjectPool the hand-off must "
                        + "be seen (#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a connection written after it went back through the ObjectPool interface still fires (#2121)")
    void usingAnInterfaceConnectionAfterReturningItIsStillReported() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowThroughInterface, bean::giveBackThroughInterface).hasIssues(),
                "the interface hand-off must not quieten a write after the return; also shows the bean "
                        + "was woven, so the quiet interface case above is not quiet by default");
    }

    @Test
    @DisplayName("an ObjectPool call that reaches a pool overriding borrowObject() still reports a write after the return (#2121)")
    void anInterfaceCallReachingAnOverridingPoolStillReports() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        assertTrue(writeAfterGivingBack(bean::borrowSharedThroughInterface,
                        bean::giveBackSharedThroughInterface).hasIssues(),
                "the interface may reach any implementation; SharingPool's own borrowObject() lends one "
                        + "object with no lock. This scenario fires for a trusted pool too, so it does not pin "
                        + "the refusal itself: HappensBeforeTest.onlyAPoolThatLendsAsThePoolIsConfirmed does");
    }

    @Test
    @DisplayName("a connection written after it went back to the pool still fires in the default mode")
    void usingAConnectionAfterReturningItIsStillReported() throws Exception {
        PooledAccessorBean bean = new PooledAccessorBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 borrows and gives back; worker 1 borrows; then both write, worker 0 to a
        // connection it no longer holds.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean stale = Thread.currentThread().getName().endsWith("-0");
            PooledAccessorBean.Conn conn = stale ? bean.borrow() : null;
            if (stale) {
                bean.giveBack(conn);
            }
            await(step);
            if (!stale) {
                conn = bean.borrow();
            }
            await(step);
            PooledAccessorBean.use(conn);
            if (!stale) {
                bean.giveBack(conn);
            }
            await(step);
        });

        assertTrue(report.hasIssues(),
                "the write after returnObject races the next borrower's; the hand-off must not "
                        + "have quietened it");
    }
}
