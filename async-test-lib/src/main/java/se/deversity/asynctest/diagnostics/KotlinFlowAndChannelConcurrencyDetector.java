package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Detects overlapping {@code emit} calls on one kotlinx {@code FlowCollector}, and coroutines left
 * inside {@code send} or {@code receive} on a {@code Channel} nobody closed (#2172).
 *
 * <p>A {@code FlowCollector} assumes its {@code emit} calls come one at a time: the operators
 * downstream of it, and a custom collector's own accumulator, are not thread-safe. Two coroutines
 * that emit into one collector at once, as {@code coroutineScope { launch { emit(a) }; launch {
 * emit(b) } }} or two producers sharing a hand-written collector do, interleave inside it and lose
 * or corrupt what it accumulates. The {@code flow { }} builder throws on an emit from another
 * coroutine; a custom collector, {@code unsafeFlow} or a collector handed around by hand does not.
 * {@code MutableSharedFlow} and {@code MutableStateFlow} are thread-safe by contract and exempt, and
 * so is the collector {@code merge} hands to each of its flows, whose emit is a channel's send.
 *
 * <p>A coroutine that suspends in {@code send} on a rendezvous or full {@code Channel}, or in
 * {@code receive} on an empty one, waits as a heap continuation, not a blocked thread, so
 * {@code DEADLOCKS} and {@code BLOCKING_QUEUE} see nothing when its peer has gone and nobody
 * closes or cancels the channel. It hangs until its scope is cancelled, if ever.
 *
 * <p>Call {@link #recordEmitStart(Object, Object)} and {@link #recordEmitEnd(Object, Object)} around
 * each {@code emit}, with the collector and the emitting coroutine's {@code Job} (or {@code null}
 * for the calling thread). Call {@link #recordChannelWaitStart(Object, String)} and
 * {@link #recordChannelWaitEnd(Object, String)} around each {@code send} or {@code receive}, the end
 * in a {@code finally} so a cancelled wait counts as ended, and {@link #recordChannelClosed(Object)}
 * on {@code close()} or {@code cancel()}. {@code concurrentEmit} ({@code HIGH}) is judged when an
 * emit starts while another emitter is inside one on the same collector. {@code stuckChannelWaiter}
 * ({@code HIGH}) is judged when the run ends: a channel not closed with senders or receivers still
 * inside, after a shared grace of {@value #TEARDOWN_GRACE_MILLIS} ms in all for them to return.
 *
 * <p>With the agent ({@code fields=true}, #2194) nothing needs recording: every woven
 * {@code FlowCollector.emit}, {@code send} and {@code receive} in {@code includes=} is recorded from
 * the call until it returns, which for a call that suspended is the coroutine step that resumes it,
 * and {@code close} and {@code cancel} mark the channel closed. Calls are heard on the run's own
 * threads, as every agent feed is.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY)}:
 * <pre>{@code
 * val d = AsyncTestContext.kotlinFlowAndChannelConcurrencyDetector()
 * d.recordEmitStart(sink, coroutineContext[Job])
 * try { sink.emit(event) } finally { d.recordEmitEnd(sink, coroutineContext[Job]) }
 * d.recordChannelWaitStart(channel, "send")
 * try { channel.send(x) } finally { d.recordChannelWaitEnd(channel, "send") }
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED,
    note = "Per-collector and per-channel state in the weakly keyed ConcurrentHashMap of "
        + "AbstractInstanceDetector; each state's emitters in flight, overlap count, waiter counts and "
        + "closed flag change only under that state's own monitor, so an emit is judged against "
        + "exactly the emitters inside when it starts.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/KotlinFlowAndChannelConcurrencyDetectorTest.java"
)
public final class KotlinFlowAndChannelConcurrencyDetector
        extends AbstractInstanceDetector<KotlinFlowAndChannelConcurrencyDetector.TargetState> {

    /** The time, in all, given to the waiters still inside at the end of the run to return. */
    static final long TEARDOWN_GRACE_MILLIS = 200;

    /** kotlinx types whose emit is thread-safe: two by contract, and one that only sends to a channel. */
    private static final Set<String> CONCURRENT_EMIT_ALLOWED = Set.of(
            "kotlinx.coroutines.flow.MutableSharedFlow", "kotlinx.coroutines.flow.MutableStateFlow",
            "kotlinx.coroutines.flow.internal.SendingCollector");

    private static final ClassValue<Boolean> EXEMPT = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return allowsConcurrentEmit(type);
        }
    };

    private static final String REMEDY = "Emit into one FlowCollector from one coroutine at a time: "
            + "use channelFlow { launch { send(a) } } or merge(...) to combine producers, or a "
            + "MutableSharedFlow, which allows concurrent emit. Close or cancel a Channel when its "
            + "producer or consumer stops (produce { }, consumeEach, channel.cancel()), so no "
            + "coroutine is left suspended in send or receive.";

    /** One collector or channel; guarded by its own monitor. */
    static final class TargetState {
        final String label;
        /** The emitters inside emit now, by identity; one entry per nested emit. */
        final List<Object> emitting = new ArrayList<>();
        int overlaps;
        @Nullable String lastOverlap;
        int senders;
        int receivers;
        boolean waited;
        boolean closed;

        TargetState(String label) {
            this.label = label;
        }
    }

    @Override
    TargetState newState(Object instance, String label) {
        return new TargetState(label);
    }

    /**
     * Records that {@code emitter} entered {@code emit} on {@code collector}.
     *
     * @param collector the {@code FlowCollector}; {@code null}, or a thread-safe SharedFlow, records nothing
     * @param emitter   the emitting coroutine's {@code Job}; {@code null} is the calling thread
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // an emitter is one coroutine, by identity
    public void recordEmitStart(@Nullable Object collector, @Nullable Object emitter) {
        if (collector == null || EXEMPT.get(collector.getClass())) {
            return;
        }
        Object who = emitter == null ? Thread.currentThread() : emitter;
        TargetState s = stateFor(collector, null, "collector");
        synchronized (s) {
            boolean other = false;
            for (Object inside : s.emitting) {
                if (inside != who) {
                    other = true;
                    break;
                }
            }
            if (other) {
                s.overlaps++;
                s.lastOverlap = String.format("%d emitters inside emit at once on thread '%s'",
                        s.emitting.size() + 1, Thread.currentThread().getName());
            }
            s.emitting.add(who);
        }
    }

    /**
     * Records that {@code emitter} left {@code emit} on {@code collector}.
     *
     * @param collector the {@code FlowCollector}; {@code null} records nothing
     * @param emitter   the same emitter its start named; {@code null} is the calling thread
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // an emitter is one coroutine, by identity
    public void recordEmitEnd(@Nullable Object collector, @Nullable Object emitter) {
        if (collector == null) {
            return;
        }
        TargetState s = trackedState(collector);
        if (s == null) {
            return;
        }
        Object who = emitter == null ? Thread.currentThread() : emitter;
        synchronized (s) {
            for (int i = 0; i < s.emitting.size(); i++) {
                if (s.emitting.get(i) == who) {
                    s.emitting.remove(i);
                    break;
                }
            }
        }
    }

    /**
     * Records that a coroutine entered {@code send} or {@code receive} on {@code channel}.
     *
     * @param channel the {@code Channel}; {@code null} records nothing
     * @param op      {@code "send"} or {@code "receive"}; anything else records nothing
     */
    public void recordChannelWaitStart(@Nullable Object channel, @Nullable String op) {
        if (channel == null || !isOp(op)) {
            return;
        }
        TargetState s = stateFor(channel, null, "channel");
        synchronized (s) {
            s.waited = true;
            if ("send".equals(op)) {
                s.senders++;
            } else {
                s.receivers++;
            }
        }
    }

    /**
     * Records that a {@code send} or {@code receive} on {@code channel} returned or threw.
     *
     * @param channel the {@code Channel}; {@code null} records nothing
     * @param op      the operation its start named
     */
    public void recordChannelWaitEnd(@Nullable Object channel, @Nullable String op) {
        if (channel == null || !isOp(op)) {
            return;
        }
        TargetState s = trackedState(channel);
        if (s == null) {
            return;
        }
        synchronized (s) {
            if ("send".equals(op)) {
                s.senders = Math.max(0, s.senders - 1);
            } else {
                s.receivers = Math.max(0, s.receivers - 1);
            }
        }
    }

    /**
     * Records that {@code channel} was closed or cancelled.
     *
     * @param channel the {@code Channel}; {@code null} records nothing
     */
    public void recordChannelClosed(@Nullable Object channel) {
        if (channel == null) {
            return;
        }
        TargetState s = stateFor(channel, null, "channel");
        synchronized (s) {
            s.closed = true;
        }
    }

    private static boolean isOp(@Nullable String op) {
        return "send".equals(op) || "receive".equals(op);
    }

    /** {@return whether {@code type} or a supertype is a kotlinx SharedFlow whose emit is thread-safe} */
    static boolean allowsConcurrentEmit(Class<?> type) {
        Deque<Class<?>> todo = new ArrayDeque<>();
        Set<Class<?>> seen = new HashSet<>();
        todo.add(type);
        while (!todo.isEmpty()) {
            Class<?> c = todo.poll();
            if (!seen.add(c)) {
                continue;
            }
            if (CONCURRENT_EMIT_ALLOWED.contains(c.getName())) {
                return true;
            }
            Class<?> sup = c.getSuperclass();
            if (sup != null) {
                todo.add(sup);
            }
            todo.addAll(Arrays.asList(c.getInterfaces()));
        }
        return false;
    }

    private static boolean stuck(TargetState s) {
        synchronized (s) {
            return s.waited && !s.closed && (s.senders > 0 || s.receivers > 0);
        }
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        List<TargetState> waiting = new ArrayList<>();
        for (TargetState s : states()) {
            int overlaps;
            String last;
            synchronized (s) {
                overlaps = s.overlaps;
                last = s.lastOverlap;
            }
            if (overlaps > 0 && last != null) {
                String msg = String.format("Concurrent emit on FlowCollector %s: %d emit(s) started while "
                        + "another coroutine was still inside emit on it, so the collector and the operators "
                        + "after it run concurrently (last: %s).", s.label, overlaps, last);
                Map<String, Object> attributes = new LinkedHashMap<>();
                attributes.put("issue", "concurrentEmit");
                attributes.put("collector", s.label);
                attributes.put("count", overlaps);
                attributes.put("last", last);
                ReportSections.addFinding(r.violations, r.structuredViolations, "KotlinFlowAndChannelConcurrency",
                        IssueSeverity.HIGH, msg, attributes);
            }
            if (stuck(s)) {
                waiting.add(s);
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TEARDOWN_GRACE_MILLIS);
        while (!waiting.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            waiting.removeIf(s -> !stuck(s));
        }
        waiting.removeIf(s -> !stuck(s));
        for (TargetState s : waiting) {
            int senders;
            int receivers;
            synchronized (s) {
                senders = s.senders;
                receivers = s.receivers;
            }
            String msg = String.format("Stuck channel waiter on %s: %d coroutine(s) still in send and %d in "
                    + "receive when the run ended, on a channel nobody closed or cancelled, so they stay "
                    + "suspended until their scope is cancelled.", s.label, senders, receivers);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", "stuckChannelWaiter");
            attributes.put("channel", s.label);
            attributes.put("senders", senders);
            attributes.put("receivers", receivers);
            ReportSections.addFinding(r.violations, r.structuredViolations, "KotlinFlowAndChannelConcurrency",
                    IssueSeverity.HIGH, msg, attributes);
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Forgets every collector and channel. */
    public void reset() {
        clearStates();
    }

    /** What {@link #analyze()} found. */
    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("KOTLIN FLOW AND CHANNEL CONCURRENCY", violations, REMEDY);
        }
    }
}
