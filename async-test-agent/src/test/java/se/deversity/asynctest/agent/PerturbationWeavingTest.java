package se.deversity.asynctest.agent;

import com.example.agentfixture.DirectFieldMutationBean;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A woven write after a woven read of the same field is a window where {@code perturb = true} may
 * pause a worker (#2042). Here two workers run an unmodified {@code count = count + 1} on the
 * round's bean, one of them a few microseconds late, so the OS scheduler almost never overlaps the
 * two read-modify-writes, and a perturbed run loses an update in most rounds.
 * {@code PerturbationTest} in the library covers windows the test marks itself.
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each
 * test class its own.
 */
@Tag("e2e")
class PerturbationWeavingTest {

    private static final int ROUNDS = 100;

    /** How late the second worker starts its increment, spent in unwoven code. */
    private static final long LAG_NANOS = 20_000L;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @AfterAll
    static void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** Two workers per round each increment the round's own bean once; returns the rounds that lost an update. */
    private static int roundsThatLostAnUpdate(boolean perturb) throws Throwable {
        Map<Integer, DirectFieldMutationBean> beans = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .perturb(perturb).timeoutMs(120_000).licenseMockMode(true).build(), () -> {
            int body = bodies.getAndIncrement();
            DirectFieldMutationBean bean = beans.computeIfAbsent(body / 2, r -> new DirectFieldMutationBean());
            if (body % 2 == 1) {
                long until = System.nanoTime() + LAG_NANOS;
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
            }
            bean.increment();
            AsyncTestContext.rendezvous(); // both have incremented
            if (body % 2 == 0 && bean.observedCount() != 2) {
                lost.incrementAndGet();
            }
        });
        return lost.get();
    }

    @Test
    void aWovenReadModifyWriteIsAWindowPerturbationSplits() throws Throwable {
        int plain = roundsThatLostAnUpdate(false);
        int perturbed = roundsThatLostAnUpdate(true);
        assertTrue(perturbed >= ROUNDS / 2 && perturbed > plain, "perturbed runs lost an update in " + perturbed
                + " of " + ROUNDS + " rounds, plain runs in " + plain);
    }
}
