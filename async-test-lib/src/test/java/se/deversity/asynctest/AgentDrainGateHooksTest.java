package se.deversity.asynctest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * A drain abandoned with work counted (#1950), fed only by the woven {@code AtomicInteger} and
 * {@code Executor.execute} hooks, every add form the weaver substitutes.
 *
 * <p>Each gate is opened by one increment form, the add that finds 0 followed by the schedule, and
 * drained by one decrement form on a thread that then ends, leaving a different amount counted, so
 * each finding says which pair it came from. A form whose hook does not hand its add over leaves
 * its gate unopened or undrained, and that gate's finding is missing.
 */
class AgentDrainGateHooksTest {

    /** An executor outside the JDK, so the hook hands the task over untouched; it runs nothing. */
    static final class EventLoop implements Executor {
        @Override
        public void execute(Runnable command) {
            // the test drains on a thread of its own
        }
    }

    /** The scheduled drain; the finding names it. */
    static final class Flush implements Runnable {
        @Override
        public void run() {
            // never run: the executor drops it
        }
    }

    private static final List<ToIntFunction<AtomicInteger>> OPENS = List.of(
            TelemetryRegistry::incrementAndGetAtomicInteger,
            TelemetryRegistry::getAndIncrementAtomicInteger,
            TelemetryRegistry::incrementAndGetAtomicIntegerUnrelated,
            TelemetryRegistry::getAndIncrementAtomicIntegerUnrelated,
            c -> TelemetryRegistry.addAndGetAtomicInteger(c, 1),
            c -> TelemetryRegistry.getAndAddAtomicInteger(c, 1),
            c -> TelemetryRegistry.addAndGetAtomicIntegerUnrelated(c, 1),
            c -> TelemetryRegistry.getAndAddAtomicIntegerUnrelated(c, 1));

    private static final List<ToIntFunction<AtomicInteger>> DRAINS = List.of(
            TelemetryRegistry::decrementAndGetAtomicInteger,
            TelemetryRegistry::getAndDecrementAtomicInteger,
            TelemetryRegistry::decrementAndGetAtomicIntegerUnrelated,
            TelemetryRegistry::getAndDecrementAtomicIntegerUnrelated,
            c -> TelemetryRegistry.addAndGetAtomicInteger(c, -1),
            c -> TelemetryRegistry.getAndAddAtomicInteger(c, -1),
            c -> TelemetryRegistry.addAndGetAtomicIntegerUnrelated(c, -1),
            c -> TelemetryRegistry.getAndAddAtomicIntegerUnrelated(c, -1));

    @Test
    void everyWovenAddFormOpensAndDrainsAGate() throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        Executor loop = new EventLoop();
        AtomicInteger[] counters = new AtomicInteger[OPENS.size()];
        AsyncTestContext.install(context);
        try {
            for (int form = 0; form < OPENS.size(); form++) {
                AtomicInteger counter = new AtomicInteger();
                counters[form] = counter;
                OPENS.get(form).applyAsInt(counter);       // finds 0
                AgentConcurrencyUtilHooks.execute(loop, new Flush());
                counter.addAndGet(form + 2);               // work the drain leaves: form + 2 after its take
                ToIntFunction<AtomicInteger> drain = DRAINS.get(form);
                Thread drainer = new Thread(() -> drain.applyAsInt(counter), "drainer-" + form);
                drainer.start();
                drainer.join(10_000);
                assertFalse(drainer.isAlive());
            }
            Thread.sleep(2_100); // the analysis calls a drain abandoned after 2 s untouched
            String report = AsyncTestContext.missedSignalDetector().analyze().toString();
            for (int form = 0; form < OPENS.size(); form++) {
                assertTrue(report.contains("Flush stopped draining")
                                && report.contains("its last drain left " + (form + 2) + " and returned"),
                        "add form " + form + " (open) or " + form + " (drain) was not handed over: " + report);
            }
            assertTrue(report.contains("EventLoop"), report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }
}
