package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingConsumer;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A user's object whose {@code toString()} returns {@code null} or throws is still reported on.
 *
 * <p>Apache Derby has such a map key (#1704). The label became {@code null}, building the report
 * threw, and the whole detector was skipped while the test passed.
 */
class ObjectsWithoutATextFormTest {

    /** Prints as {@code null}. */
    static final class NullText {
        @Override
        public String toString() {
            return null;
        }
    }

    /** Does not print at all. */
    static final class ThrowingText {
        @Override
        public String toString() {
            throw new IllegalStateException("no text form");
        }
    }

    /** Runs {@code check} on an object of each kind, reporting both outcomes. */
    private static void forBoth(ThrowingConsumer<Object> check) {
        assertAll(() -> check.accept(new NullText()), () -> check.accept(new ThrowingText()));
    }

    private static Object another(Object like) {
        return like instanceof NullText ? new NullText() : new ThrowingText();
    }

    private static void onAnotherThread(Runnable body) throws InterruptedException {
        Throwable[] thrown = new Throwable[1];
        Thread thread = new Thread(body);
        thread.setUncaughtExceptionHandler((t, e) -> thrown[0] = e);
        thread.start();
        thread.join();
        if (thrown[0] != null) {
            throw new AssertionError("the record call threw into the caller", thrown[0]);
        }
    }

    @Test
    @DisplayName("a racing check-then-act on such a key is reported")
    void aRacingMapKeyIsReported() {
        forBoth(this::aRacingMapKeyIsReported);
    }

    private void aRacingMapKeyIsReported(Object key) throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<Object, String> map = new ConcurrentHashMap<>();
        d.recordCheckThenAct(map, key, "fill", Thread.currentThread());
        onAnotherThread(() -> d.recordCheckThenAct(map, key, "fill", Thread.currentThread()));

        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertTrue(report.violations.get(0).contains(key.getClass().getSimpleName()), report.toString());
    }

    @Test
    @DisplayName("the label is numbered, not an identity hash, and the same object keeps it")
    void theLabelIsStable() {
        forBoth(object -> {
            UnnamedLabels labels = new UnnamedLabels();
            String kind = object.getClass().getSimpleName();
            assertEquals(kind + "@1", labels.textOf(object));
            assertEquals(kind + "@2", labels.textOf(another(object)));
            assertEquals(kind + "@1", labels.textOf(object));
            assertEquals("null", labels.textOf(null));
            assertEquals("text", labels.textOf("text"));
        });
    }

    @Test
    @DisplayName("two threads on two such keys stay silent")
    void twoThreadsOnTwoKeysStaySilent() {
        forBoth(this::twoThreadsOnTwoKeysStaySilent);
    }

    private void twoThreadsOnTwoKeysStaySilent(Object key) throws Exception {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        ConcurrentMap<Object, String> map = new ConcurrentHashMap<>();
        Object other = another(key);
        d.recordCheckThenAct(map, key, "fill", Thread.currentThread());
        onAnotherThread(() -> d.recordCheckThenAct(map, other, "fill", Thread.currentThread()));

        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("a recursive compute on such a key is reported, and a plain one is not")
    void aRecursiveComputeIsReported() {
        forBoth(this::aRecursiveComputeIsReported);
    }

    private void aRecursiveComputeIsReported(Object key) {
        var plain = new ConcurrentMapComputeRecursionDetector();
        ConcurrentMap<Object, String> map = new ConcurrentHashMap<>();
        Thread t = Thread.currentThread();
        plain.recordComputeStart(map, key, t, "cache");
        plain.recordComputeEnd(map, key, t);
        assertFalse(plain.analyze().hasIssues());

        var nested = new ConcurrentMapComputeRecursionDetector();
        nested.recordComputeStart(map, key, t, "cache");
        nested.recordComputeStart(map, key, t, "cache");
        assertTrue(nested.analyze().hasIssues());
        assertTrue(nested.analyze().recursions.get(0).contains(key.getClass().getSimpleName()),
                nested.analyze().toString());

        var crossKey = new ConcurrentMapComputeRecursionDetector();
        crossKey.recordComputeStart(map, key, t, "cache");
        crossKey.recordComputeStart(map, another(key), t, "cache");
        assertTrue(crossKey.analyze().hasIssues());
    }

    @Test
    @DisplayName("a lazy element under such a key is judged, and two keys are two elements")
    void aLazyElementIsJudged() {
        forBoth(this::aLazyElementIsJudged);
    }

    private void aLazyElementIsJudged(Object key) {
        Thread t = Thread.currentThread();
        var twice = new LazyCollectionMisuseDetector();
        for (int i = 0; i < 2; i++) {
            twice.recordComputeStart("BOARDS", key, t);
            twice.recordComputeEnd("BOARDS", key, t, "same");
        }
        assertTrue(twice.analyze().hasIssues());

        var once = new LazyCollectionMisuseDetector();
        for (Object each : List.of(key, another(key))) {
            once.recordComputeStart("BOARDS", each, t);
            once.recordComputeEnd("BOARDS", each, t, "same");
        }
        assertFalse(once.analyze().hasIssues());
    }

    @Test
    @DisplayName("a lazy constant computed to two such values is reported")
    void aNonDeterministicLazyConstantIsReported() {
        forBoth(this::aNonDeterministicLazyConstantIsReported);
    }

    private void aNonDeterministicLazyConstantIsReported(Object value) {
        var d = new LazyConstantMisuseDetector();
        Thread t = Thread.currentThread();
        for (Object each : List.of(value, another(value))) {
            d.recordComputeStart("CONFIG", t);
            d.recordComputeEnd("CONFIG", t, each);
        }
        assertTrue(d.analyze().toString().contains("two computations produced different values"),
                d.analyze().toString());
    }

    @Test
    @DisplayName("a completion race between two such values is reported")
    void aCompletionRaceIsReported() {
        forBoth(this::aCompletionRaceIsReported);
    }

    private void aCompletionRaceIsReported(Object value) throws Exception {
        var d = new CompletableFutureCompletionRaceDetector();
        CompletableFuture<Object> future = new CompletableFuture<>();
        Object other = another(value);
        d.recordCompletionAttempt(future, "result", value, true, Thread.currentThread());
        onAnotherThread(() -> d.recordCompletionAttempt(future, "result", other, false, Thread.currentThread()));
        assertTrue(d.analyze().hasIssues());
    }
}
