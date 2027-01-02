package se.deversity.asynctest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.Reference;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.function.IntUnaryOperator;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * A drain abandoned with work counted (#1950), fed only by the woven {@code AtomicInteger} and
 * {@code Executor.execute} hooks, every add form the weaver substitutes.
 *
 * <p>Each gate is opened by one positive form, the add that finds 0 followed by the schedule, and
 * drained inside its task by one negative form on a thread that then ends, leaving a different
 * amount counted, so each finding says which pair it came from. A form whose hook does not hand
 * its add over, or hands over the wrong value, leaves its gate unopened, undrained or misread, and
 * that gate's finding is missing.
 */
class AgentDrainGateHooksTest {

    /** An executor outside the JDK, so the hook hands the task over untouched; it runs nothing. */
    static final class EventLoop implements Executor {
        @Override
        public void execute(Runnable command) {
            // the test runs the drain on a thread of its own
        }
    }

    /** An executor that refuses every task. */
    static final class Refusing implements Executor {
        @Override
        public void execute(Runnable command) {
            throw new RejectedExecutionException("shut down");
        }
    }

    /** The scheduled drain; its run is where the take happens, and the finding names it. */
    static final class Flush implements Runnable {
        private final AtomicInteger counter;
        private final ToIntFunction<AtomicInteger> take;

        Flush(AtomicInteger counter, ToIntFunction<AtomicInteger> take) {
            this.counter = counter;
            this.take = take;
        }

        @Override
        public void run() {
            take.applyAsInt(counter);
        }
    }

    /** Refused, and never run. */
    static final class Refused implements Runnable {
        @Override
        public void run() {
            // never run
        }
    }

    private record Form(ToIntFunction<AtomicInteger> apply, int delta) {
    }

    private static final List<Form> OPENS = List.of(
            new Form(TelemetryRegistry::incrementAndGetAtomicInteger, 1),
            new Form(TelemetryRegistry::getAndIncrementAtomicInteger, 1),
            new Form(TelemetryRegistry::incrementAndGetAtomicIntegerUnrelated, 1),
            new Form(TelemetryRegistry::getAndIncrementAtomicIntegerUnrelated, 1),
            new Form(c -> TelemetryRegistry.addAndGetAtomicInteger(c, 3), 3),
            new Form(c -> TelemetryRegistry.getAndAddAtomicInteger(c, 3), 3),
            new Form(c -> TelemetryRegistry.addAndGetAtomicIntegerUnrelated(c, 3), 3),
            new Form(c -> TelemetryRegistry.getAndAddAtomicIntegerUnrelated(c, 3), 3));

    private static final List<Form> TAKES = List.of(
            new Form(TelemetryRegistry::decrementAndGetAtomicInteger, -1),
            new Form(TelemetryRegistry::getAndDecrementAtomicInteger, -1),
            new Form(TelemetryRegistry::decrementAndGetAtomicIntegerUnrelated, -1),
            new Form(TelemetryRegistry::getAndDecrementAtomicIntegerUnrelated, -1),
            new Form(c -> TelemetryRegistry.addAndGetAtomicInteger(c, -2), -2),
            new Form(c -> TelemetryRegistry.getAndAddAtomicInteger(c, -2), -2),
            new Form(c -> TelemetryRegistry.addAndGetAtomicIntegerUnrelated(c, -2), -2),
            new Form(c -> TelemetryRegistry.getAndAddAtomicIntegerUnrelated(c, -2), -2));

    private static AsyncTestContext newContext() {
        return new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
    }

    private static void runAndWait(Runnable task, String name) throws InterruptedException {
        Thread thread = new Thread(task, name);
        thread.start();
        thread.join(10_000);
        assertFalse(thread.isAlive());
    }

    private static String reportOf(AsyncTestContext context) {
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.missedSignalDetector().analyze().toString();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    void everyWovenAddFormFeedsTheGateItsHookNames() throws InterruptedException {
        AsyncTestContext opener = newContext();
        AsyncTestContext adder = newContext();
        Executor loop = new EventLoop();
        AsyncTestContext.install(opener);
        AtomicInteger shared = new AtomicInteger();
        AtomicInteger fallback = new AtomicInteger();
        AtomicInteger[] counters = new AtomicInteger[OPENS.size()];
        try {
            for (int form = 0; form < OPENS.size(); form++) {
                AtomicInteger counter = new AtomicInteger();
                counters[form] = counter;
                OPENS.get(form).apply().applyAsInt(counter);          // finds 0
                Flush flush = new Flush(counter, TAKES.get(form).apply());
                AgentConcurrencyUtilHooks.execute(loop, flush);
                counter.addAndGet(form + 2 - TAKES.get(form).delta() - OPENS.get(form).delta() + 2);
                runAndWait(flush, "drainer-" + form);                 // leaves form + 4
            }
            // A gate opened by this run that another run only adds to: the add hook watches it.
            TelemetryRegistry.getAndIncrementAtomicInteger(shared);
            AgentConcurrencyUtilHooks.execute(loop, new Flush(shared, c -> TelemetryRegistry.addAndGetAtomicInteger(c, -1)));
            // A refused schedule and its caller's compensating take: the gate it opened is withdrawn,
            // so the fallback schedule from 0 opens a gate of its own.
            TelemetryRegistry.getAndIncrementAtomicInteger(fallback);
            assertThrows(RejectedExecutionException.class,
                    () -> AgentConcurrencyUtilHooks.execute(new Refusing(), new Refused()));
            TelemetryRegistry.decrementAndGetAtomicInteger(fallback);
            TelemetryRegistry.getAndIncrementAtomicInteger(fallback);
            Flush fallbackFlush = new Flush(fallback, c -> TelemetryRegistry.addAndGetAtomicInteger(c, -1));
            AgentConcurrencyUtilHooks.execute(loop, fallbackFlush);
            fallback.addAndGet(30);
            runAndWait(fallbackFlush, "fallback-drainer");            // leaves 30
        } finally {
            AsyncTestContext.uninstall();
        }
        shared.addAndGet(20);
        runAndWait(new Flush(shared, c -> TelemetryRegistry.addAndGetAtomicInteger(c, -1)), "shared-drainer");
        runAndWait(() -> {
            AsyncTestContext.install(adder);
            try {
                TelemetryRegistry.getAndIncrementAtomicInteger(shared);   // finds 20, only adds
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "adder");

        Thread.sleep(2_100); // the analysis calls a drain abandoned after 2 s untouched
        String report = reportOf(opener);
        for (int form = 0; form < OPENS.size(); form++) {
            assertTrue(report.contains("the last take from it left " + (form + 4) + ","),
                    "open form " + form + " or take form " + form + " was not handed over as made: " + report);
        }
        assertTrue(report.contains("Flush stopped draining") && report.contains("on EventLoop"), report);
        assertTrue(report.contains(" holds 30, the last take from it left 30,"),
                "the fallback's own gate after the refusal: " + report);
        assertFalse(report.contains("Refused"), report);
        // The gates hold their counters weakly, as they must; here the counters stay reachable until
        // the reports are read, as the object owning a real counter keeps it.
        Reference.reachabilityFence(counters);
        Reference.reachabilityFence(shared);
        Reference.reachabilityFence(fallback);
        String adderReport = reportOf(adder);
        assertEquals(1, adderReport.lines().filter(l -> l.contains("stopped draining")).count(),
                "a run whose thread only added to a gate judges it: " + adderReport);
        assertTrue(adderReport.contains(" holds 21, the last take from it left 20,"), adderReport);
        Reference.reachabilityFence(shared);
    }

    /** A counter kept in a field, as Reactor's operators keep theirs. */
    static final class Fields {
        static final AtomicIntegerFieldUpdater<Fields> INT = AtomicIntegerFieldUpdater.newUpdater(Fields.class, "ints");
        static final AtomicLongFieldUpdater<Fields> LONG = AtomicLongFieldUpdater.newUpdater(Fields.class, "longs");
        volatile int ints;
        volatile long longs;
    }

    /** The woven add of one and the woven swap of a counter, each made and then told to its hook. */
    private record Counter(String name, Runnable add, IntUnaryOperator swapTo) {
    }

    private static List<Counter> counters() {
        AtomicInteger ints = new AtomicInteger();
        AtomicLong longs = new AtomicLong();
        Fields fields = new Fields();
        return List.of(
                new Counter("AtomicInteger", () -> AgentConcurrencyUtilHooks.counterAdded(ints, ints.getAndIncrement(), 1), next -> {
                    int previous = ints.getAndSet(next);
                    AgentConcurrencyUtilHooks.counterSwapped(ints, previous, next);
                    return previous;
                }),
                new Counter("AtomicLong", () -> AgentConcurrencyUtilHooks.longCounterAdded(longs, longs.getAndIncrement(), 1), next -> {
                    long previous = longs.getAndSet(next);
                    AgentConcurrencyUtilHooks.longCounterSwapped(longs, previous, next);
                    return (int) previous;
                }),
                new Counter("AtomicIntegerFieldUpdater",
                        () -> AgentConcurrencyUtilHooks.fieldCounterAdded(fields, Fields.INT, Fields.INT.getAndIncrement(fields), 1), next -> {
                            int previous = Fields.INT.getAndSet(fields, next);
                            AgentConcurrencyUtilHooks.fieldCounterSwapped(fields, Fields.INT, previous, next);
                            return previous;
                        }),
                new Counter("AtomicLongFieldUpdater",
                        () -> AgentConcurrencyUtilHooks.longFieldCounterAdded(fields, Fields.LONG, Fields.LONG.getAndIncrement(fields), 1), next -> {
                            long previous = Fields.LONG.getAndSet(fields, next);
                            AgentConcurrencyUtilHooks.longFieldCounterSwapped(fields, Fields.LONG, previous, next);
                            return (int) previous;
                        }));
    }

    /** The drain of a {@link Counter}: takes everything. */
    private record TakesAll(Counter counter) implements Runnable {
        @Override
        public void run() {
            counter.swapTo().applyAsInt(0);
        }
    }

    /**
     * A drain's gate belongs to the counter, so it outlives the run that opened it. A later run whose thread raises
     * that counter by a swap owes it a drain too, and is the one that sees the work left behind; a run that raised
     * nothing is not blamed for the same counter.
     */
    @Test
    void aRunThatRaisesAGatedCounterBySwapAnswersForIt() throws InterruptedException {
        Map<String, AsyncTestContext> raised = new LinkedHashMap<>();
        AsyncTestContext bystander = newContext();
        for (Counter counter : counters()) {
            AsyncTestContext.install(newContext());
            TakesAll drain = new TakesAll(counter);
            counter.add().run();
            AgentConcurrencyUtilHooks.execute(new EventLoop(), drain);
            runAndWait(drain, "drain");
            AsyncTestContext.uninstall();

            AsyncTestContext later = newContext();
            AsyncTestContext.install(later);
            counter.swapTo().applyAsInt(1); // and no thread schedules the drain for it
            AsyncTestContext.uninstall();
            raised.put(counter.name(), later);
        }
        Thread.sleep(2_100); // the analysis calls a drain abandoned after 2 s untouched
        for (Map.Entry<String, AsyncTestContext> run : raised.entrySet()) {
            String report = reportOf(run.getValue());
            assertTrue(report.contains("stopped draining with work still counted"), run.getKey() + ": " + report);
        }
        assertFalse(reportOf(bystander).contains("stopped draining"), "this run raised none of them");
    }
}
