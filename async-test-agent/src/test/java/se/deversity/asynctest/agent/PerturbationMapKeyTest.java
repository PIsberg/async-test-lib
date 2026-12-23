package se.deversity.asynctest.agent;

import com.example.agentfixture.MapCheckThenAct;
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
 * A {@code get} of a map key and a later {@code put} of the same key by the same worker is a window
 * where {@code perturb = true} may pause it (#2072), as a read and a write of one field are
 * ({@code PerturbationWeavingTest}). Two workers per round run an unmodified get-then-put on the
 * round's own {@code ConcurrentHashMap}, one of them a few microseconds late, so the OS scheduler
 * almost never overlaps them; a round where both built a value lost the check.
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each
 * test class its own.
 */
@Tag("e2e")
class PerturbationMapKeyTest {

    private static final int ROUNDS = 100;

    /** What a map starts with under {@code "key"}: the value {@code getOrReplace} replaces. */
    private static final Object PLACEHOLDER = new Object();

    /** How late the second worker starts its check, spent in unwoven code. */
    private static final long LAG_NANOS = 200_000L;

    @BeforeAll
    static void attachWithCallWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    @AfterAll
    static void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** {@return the rounds in which both workers found the key absent and built a value} */
    private static int roundsThatBuiltTwo(boolean perturb) throws Throwable {
        return roundsThatBuiltTwo(perturb, false);
    }

    /** As above; {@code replace} runs the check-then-act with {@code Map.replace} (#2095). */
    private static int roundsThatBuiltTwo(boolean perturb, boolean replace) throws Throwable {
        Map<Integer, Map<String, Object>> maps = new ConcurrentHashMap<>();
        Map<Integer, Object> first = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger two = new AtomicInteger();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .perturb(perturb).timeoutMs(120_000).licenseMockMode(true).build(), () -> {
            int body = bodies.getAndIncrement();
            Map<String, Object> map = maps.computeIfAbsent(body / 2, r -> new ConcurrentHashMap<>(Map.of("key", PLACEHOLDER)));
            if (body % 2 == 1) {
                long until = System.nanoTime() + LAG_NANOS;
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
            }
            Object mine = replace ? MapCheckThenAct.getOrReplace(map, "key", PLACEHOLDER)
                    : MapCheckThenAct.getOrBuild(map, "other");
            Object other = first.putIfAbsent(body / 2, mine);
            AsyncTestContext.rendezvous(); // both have checked
            if (other != null && other != mine) {
                two.incrementAndGet();
            }
        });
        return two.get();
    }

    @Test
    void aGetThenPutOfOneKeyIsAWindowPerturbationSplits() throws Throwable {
        int plain = roundsThatBuiltTwo(false);
        int perturbed = roundsThatBuiltTwo(true);
        assertTrue(perturbed >= ROUNDS / 2 && perturbed > plain, "perturbed runs built two values in " + perturbed
                + " of " + ROUNDS + " rounds, plain runs in " + plain);
    }

    @Test
    void aGetThenReplaceOfOneKeyIsAWindowPerturbationSplits() throws Throwable {
        int plain = roundsThatBuiltTwo(false, true);
        int perturbed = roundsThatBuiltTwo(true, true);
        assertTrue(perturbed >= ROUNDS / 2 && perturbed > plain, "perturbed runs replaced two values in "
                + perturbed + " of " + ROUNDS + " rounds, plain runs in " + plain);
    }
}
