package se.deversity.asynctest.agent;

import com.example.agentfixture.DirectFieldMutationBean;
import com.example.agentfixture.HandedIncrement;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code perturb = true} pauses a thread the body starts, and a task the body hands to a pool, in
 * a race window, not only the workers (#2073). Each worker hands an unmodified
 * {@code count = count + 1} on the round's bean to another thread, one of them a few microseconds
 * late, so the OS scheduler almost never overlaps the two read-modify-writes; a perturbed run
 * loses an update in most rounds only when the handed thread can pause. The worker case is
 * {@code PerturbationWeavingTest}.
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each
 * test class its own.
 */
@Tag("e2e")
class PerturbationAdoptionTest {

    private static final int ROUNDS = 100;

    /** How late the second handed increment starts, spent in a spin. */
    private static final long LAG_NANOS = 20_000L;

    @BeforeAll
    static void attachWithFieldAndCallWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
    }

    @AfterAll
    static void stopRegistry() {
        TelemetryRegistry.stop();
    }

    private interface Handing {
        void hand(DirectFieldMutationBean bean, long lagNanos) throws Exception;
    }

    /** Two workers per round each hand one increment of the round's bean on; returns the rounds that lost one. */
    private static int roundsThatLostAnUpdate(boolean perturb, Handing handing) throws Throwable {
        Map<Integer, DirectFieldMutationBean> beans = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .perturb(perturb).timeoutMs(120_000).licenseMockMode(true).build(), () -> {
            int body = bodies.getAndIncrement();
            DirectFieldMutationBean bean = beans.computeIfAbsent(body / 2, r -> new DirectFieldMutationBean());
            handing.hand(bean, body % 2 == 1 ? LAG_NANOS : 0L);
            AsyncTestContext.rendezvous(); // both have incremented
            if (body % 2 == 0 && bean.observedCount() != 2) {
                lost.incrementAndGet();
            }
        });
        return lost.get();
    }

    private static void assertPerturbedSplitsTheWindow(Handing handing) throws Throwable {
        int plain = roundsThatLostAnUpdate(false, handing);
        int perturbed = roundsThatLostAnUpdate(true, handing);
        // Printed so each CI log keeps the margin. The workers wait in join(), so an adopted thread's
        // pause runs its drawn 20 us to 1 ms, and splits the window only when it outlasts the other
        // thread's start. On Windows parkNanos rounds every pause up to the 1 ms timer tick: 99 to
        // 100 of 100, also with 16 busy loops beside it. Linux keeps the short ones short: 39 of 100
        // once on CI's JDK 21 leg, against 2 plain, which is still the split this test is for. A busy
        // Windows runner lost one in 37 plain rounds once, against 100, so what the pauses add is asked
        // for, not a multiple of the plain rounds, which past 33 of them no run could reach.
        System.out.println("perturbation.adoption perturbed=" + perturbed + " plain=" + plain);
        assertTrue(perturbed - plain >= ROUNDS / 4, "perturbed runs lost an update in "
                + perturbed + " of " + ROUNDS + " rounds, plain runs in " + plain);
    }

    @Test
    void aThreadTheBodyStartsPausesInItsWindow() throws Throwable {
        assertPerturbedSplitsTheWindow(HandedIncrement::onThread);
    }

    @Test
    void aTaskTheBodyHandsToAPoolPausesInItsWindow() throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            assertPerturbedSplitsTheWindow((bean, lag) -> HandedIncrement.onPool(pool, bean, lag));
        } finally {
            pool.shutdownNow();
        }
    }
}
