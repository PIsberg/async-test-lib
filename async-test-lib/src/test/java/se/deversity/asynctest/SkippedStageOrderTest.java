package se.deversity.asynctest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * A stage whose function never runs, an {@code exceptionally} after a success or a {@code thenApply} after a
 * failure, is done because the stage before it is, so whoever joins it comes after the work before it.
 */
@Timeout(60)
class SkippedStageOrderTest {

    private static final class Box {
        int value;
    }

    private Runnable clocksEnd;

    @BeforeEach
    void drain() {
        // As the runner does. The JVM is shared (#2336), and without it every link of a long chain copies the clock entries
        // of the threads earlier classes started: longChainsAreFollowed ran into its 60 s on 16 cores.
        clocksEnd = HappensBefore.runStarted();
        TelemetryRegistry.start(); // as the agent does; nothing empties the ring of events otherwise
    }

    @AfterEach
    void stop() {
        TelemetryRegistry.stop();
        clocksEnd.run();
    }

    /** One link of a chain, made with the hooks. */
    private interface Link extends Function<CompletableFuture<Object>, CompletableFuture<Object>> { }

    @SuppressWarnings("unchecked")
    private static <T> T erased(Object value) {
        return (T) value;
    }

    private static final Map<String, Link> AFTER_A_SUCCESS = new LinkedHashMap<>();
    private static final Map<String, Link> AFTER_A_FAILURE = new LinkedHashMap<>();

    static {
        Function<Object, Object> value = seen -> seen;
        AFTER_A_SUCCESS.put("exceptionally", f -> AgentConcurrencyUtilHooks.exceptionally(f, erased(value)));
        AFTER_A_SUCCESS.put("exceptionallyAsync", f -> AgentConcurrencyUtilHooks.exceptionallyAsync(f, erased(value)));
        AFTER_A_SUCCESS.put("exceptionallyCompose", f -> AgentConcurrencyUtilHooks.exceptionallyCompose(f,
                erased((Function<Object, Object>) seen -> CompletableFuture.completedFuture(seen))));
        AFTER_A_FAILURE.put("thenApply", f -> AgentConcurrencyUtilHooks.thenApply(f, value));
        AFTER_A_FAILURE.put("thenApplyAsync", f -> AgentConcurrencyUtilHooks.thenApplyAsync(f, value));
        AFTER_A_FAILURE.put("thenRun", f -> erased(AgentConcurrencyUtilHooks.thenRun(f, () -> { })));
        AFTER_A_FAILURE.put("thenCompose", f -> AgentConcurrencyUtilHooks.thenCompose(f,
                CompletableFuture::completedFuture));
        AFTER_A_FAILURE.put("thenCombine", f -> AgentConcurrencyUtilHooks.thenCombine(
                CompletableFuture.completedFuture("other"), erased(f), (one, two) -> one));
    }

    /** A task writes a box, and whoever joins what {@code chain} made of its future reads it. */
    private static boolean reported(boolean fails, boolean join, List<Link> chain) throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        CompletableFuture<Object> last = AgentConcurrencyUtilHooks.supplyAsync(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            if (fails) {
                throw new IllegalStateException("the work's own");
            }
            return "v";
        });
        for (Link link : chain) {
            last = link.apply(last);
        }
        try {
            if (join) {
                AgentConcurrencyUtilHooks.join(last);
            } else {
                last.join(); // unwoven: orders nothing as far as the model knows
            }
        } catch (CompletionException expected) {
            assertTrue(fails, "failed: " + expected);
        }
        detector.recordFieldRead(box, "value");
        return detector.analyzeRaceConditions().hasIssues();
    }

    /** A future made on one thread and joined on another, which then reads what the work wrote. */
    private static boolean joinedElsewhereReported(Function<Runnable, CompletableFuture<Object>> made) throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<CompletableFuture<Object>> shared = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread maker = new Thread(() -> shared.set(made.apply(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
        })));
        maker.start();
        maker.join();
        Thread reader = new Thread(() -> {
            try {
                AgentConcurrencyUtilHooks.join(shared.get());
                detector.recordFieldRead(box, "value");
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                failed.set(thrown);
            }
        });
        reader.start();
        reader.join();
        assertNull(failed.get());
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a thread that did not make the future comes after the work behind it too")
    void aFutureMadeOfOthersOrdersAnotherThread() throws Exception {
        assertFalse(joinedElsewhereReported(work -> AgentConcurrencyUtilHooks.exceptionally(
                erased(AgentConcurrencyUtilHooks.runAsync(work)), seen -> null)), "a skipped handler");
        assertFalse(joinedElsewhereReported(work -> erased(AgentConcurrencyUtilHooks.allOf(
                new CompletableFuture<?>[] {AgentConcurrencyUtilHooks.runAsync(work)}))), "an allOf");
        assertFalse(joinedElsewhereReported(work -> AgentConcurrencyUtilHooks.copy(
                erased(AgentConcurrencyUtilHooks.runAsync(work)))), "a copy");
        assertFalse(joinedElsewhereReported(work -> AgentConcurrencyUtilHooks.thenCompose(
                CompletableFuture.completedFuture("v"), seen -> AgentConcurrencyUtilHooks.runAsync(work))), "a composed stage");
        CompletableFuture<Object> pending = new CompletableFuture<>();
        assertTrue(joinedElsewhereReported(work -> {
            AgentConcurrencyUtilHooks.runAsync(work).join();
            pending.complete("v"); // unwoven, as the join
            return erased(AgentConcurrencyUtilHooks.allOf(new CompletableFuture<?>[] {pending}));
        }), "an allOf of a future that says nothing of the work");
    }

    /** {@code step(i).thenCompose(x -> loop(i + 1))}, the usual way to write a loop of asynchronous steps. */
    private static CompletableFuture<Object> loop(int left, Runnable last) {
        if (left == 0) {
            last.run();
            return CompletableFuture.completedFuture("done");
        }
        return AgentConcurrencyUtilHooks.thenComposeAsync(CompletableFuture.completedFuture("v"),
                seen -> loop(left - 1, last));
    }

    @Test
    @DisplayName("long chains of futures can be joined, and still order their reader")
    void longChainsAreFollowed() throws Exception {
        int length = 100_000;
        assertFalse(joinedReported(work -> loop(length, work)), "an asynchronous loop");
        assertFalse(joinedReported(work -> {
            CompletableFuture<Object> tail = erased(AgentConcurrencyUtilHooks.runAsync(work));
            for (int i = 0; i < length; i++) {
                tail = AgentConcurrencyUtilHooks.exceptionally(tail, seen -> null);
            }
            return tail;
        }), "a chain of handlers nothing called");
        assertFalse(joinedReported(work -> {
            CompletableFuture<Object> tail = erased(AgentConcurrencyUtilHooks.runAsync(work));
            for (int i = 0; i < length; i++) {
                tail = erased(AgentConcurrencyUtilHooks.allOf(new CompletableFuture<?>[] {tail, tail}));
            }
            return tail;
        }), "an allOf of an allOf, and so on, each named twice");
    }

    /** As {@link #joinedElsewhereReported}, on the thread that made the future. */
    private static boolean joinedReported(Function<Runnable, CompletableFuture<Object>> made) {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AgentConcurrencyUtilHooks.join(made.apply(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
        }));
        detector.recordFieldRead(box, "value");
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a join of a stage whose function was skipped comes after the work before it")
    void aSkippedStageOrdersItsReader() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (boolean fails : new boolean[] {false, true}) {
            for (Map.Entry<String, Link> link : (fails ? AFTER_A_FAILURE : AFTER_A_SUCCESS).entrySet()) {
                String where = link.getKey() + (fails ? " after a failure" : " after a success");
                if (reported(fails, true, List.of(link.getValue()))) {
                    wrong.add(where);
                }
                if (reported(fails, true, List.of(link.getValue(), link.getValue(), link.getValue()))) {
                    wrong.add(where + ", three in a row");
                }
                if (!reported(fails, false, List.of(link.getValue()))) {
                    wrong.add(where + ", not joined, says nothing");
                }
            }
        }
        assertEquals(List.of(), wrong);
    }
}
