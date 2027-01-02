package se.deversity.asynctest.telemetry;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.FlagLocks;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.SynchronizerLocks;

/**
 * The ring every woven access is published to, and the thread that empties it into the callback of the run.
 * {@link TelemetryRegistry} has the public entry points.
 */
final class TelemetryDrain {

    private TelemetryDrain() { }

    private static final int BUFFER_CAPACITY = 1 << 14; // 16 384 slots

    /** How long {@link #flush()} waits for the drain thread before giving up on it. */
    private static final long FLUSH_TIMEOUT_SECONDS = 1L;

    /** How long a flush waits for the slots that are claimed and not written yet: less, so that it settles all the same. */
    private static final long UNWRITTEN_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    static final TelemetryEventBuffer BUFFER = new TelemetryEventBuffer(BUFFER_CAPACITY);

    static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /**
     * True from {@link #stop()} until the next {@link #start}. Distinct from
     * {@code !RUNNING.get()}: before the first start the registry buffers events for the
     * drain thread that {@code premain} is about to create, but after stop() no drain
     * thread will ever exist again, so {@link TelemetryRegistry#recordAccess(long, String, boolean)}
     * discards instead of filling a ring nobody empties (see its Javadoc for why that
     * distinction is load-bearing during JVM shutdown).
     *
     * <p>It guards the ring and nothing else. The happens-before model is in memory and needs no
     * drain, so the hooks update it whatever this says: when it also gated their releases and
     * acquires, one stop() in a JVM, from a test standing in for the agent, left every later woven
     * hand-off unrecorded, and kept the weekly mutation gate red, since pitest runs every test
     * class in one JVM (#891).
     */
    static final AtomicBoolean STOPPED = new AtomicBoolean(false);

    private static volatile TelemetryEventBuffer.@Nullable DrainCallback drainCallback = null;

    /**
     * Guards the compare-and-clear in {@link #clearCallbackIf}. Private so no other code can hold
     * it — a {@code static synchronized} method would lock the class object instead, which any
     * caller can also lock.
     */
    private static final Object CALLBACK_LOCK = new Object();

    private static @Nullable ScheduledExecutorService drainExecutor = null;

    private static @Nullable Thread shutdownHook = null;

    /** Behind {@link TelemetryRegistry#start}. */
    // The scheduleAtFixedRate ScheduledFuture is intentionally not retained: the periodic
    // drain is stopped by shutting down drainExecutor in stop(), not by cancelling the Future.
    @SuppressWarnings("FutureReturnValueIgnored")
    static void start(TelemetryEventBuffer.@Nullable DrainCallback callback) {
        // A run starts here, whichever path installs its consumer. Locksets registered for an
        // earlier run's fingerprints were resolved as that run's events arrived, so the table can
        // start empty; a worker thread that cached a registration re-registers on its next access.
        HeldLocks.forgetRegisteredLocksets();
        if (!RUNNING.compareAndSet(false, true)) {
            // Already running, but allow updating the callback.
            setCallback(callback);
            return;
        }
        WrappedStreams.clear(); // not while another run is in one of them
        FlagLocks.clear();
        SynchronizerLocks.clear();
        // Re-arm recordAccess before the drain exists: events published in this window
        // are buffered (the pre-start capture behavior), not dropped.
        STOPPED.set(false);
        drainCallback = callback;
        RepeatedReads.forgetAll();
        drainExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "async-test-telemetry-drain");
            t.setDaemon(true);
            return t;
        });
        drainExecutor.scheduleAtFixedRate(TelemetryDrain::drainOnce, 0, 1, TimeUnit.MILLISECONDS);
        shutdownHook = new Thread(TelemetryDrain::stop, "async-test-telemetry-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    /** Behind {@link TelemetryRegistry#setCallback}. */
    static void setCallback(TelemetryEventBuffer.@Nullable DrainCallback callback) {
        drainCallback = callback;
        RepeatedReads.forgetAll();
    }

    /** Behind {@link TelemetryRegistry#clearCallbackIf}. */
    // Identity, not equals: the question is "is this the exact registration I made", and a
    // callback that merely compares equal to ours is a different registration whose slot we have
    // no business clearing. Value equality here would reintroduce the bug this method fixes.
    @SuppressWarnings("ReferenceEquality")
    static boolean clearCallbackIf(
            TelemetryEventBuffer.@Nullable DrainCallback expected) {
        // A private lock rather than `static synchronized`. The latter takes the monitor of the
        // class object, which any code holding TelemetryDrain.class can also take, so an
        // unrelated caller could stall this compare-and-clear. It runs during test teardown,
        // where a stall is a hang in somebody's suite rather than a slow method.
        synchronized (CALLBACK_LOCK) {
            if (drainCallback == expected) { // NOPMD CompareObjectsWithEquals - identity is the point
                drainCallback = null;
                return true;
            }
            return false;
        }
    }

    /** Behind {@link TelemetryRegistry#flush}. */
    static void flush() {
        ScheduledExecutorService executor = drainExecutor;
        if (!RUNNING.get() || executor == null) {
            return;
        }
        // Nothing published since the last settled flush was drained and settled, and nothing
        // since: the drain thread has nothing to do, and asking it costs a round trip to another
        // thread, 0.2 to 0.3 ms a round with the agent off on Windows (#2054).
        long published = BUFFER.publishedCount();
        if (published == settledThrough) {
            return;
        }
        try {
            executor.submit(() -> drainAndSettle(published)).get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RejectedExecutionException ignored) { // NOPMD EmptyCatchBlock — best-effort flush, same rule as drainOnce below
            // The periodic drain will pick these up on its next cycle. Failing here would turn a
            // telemetry hiccup into a test failure, which is the wrong trade for a detector feed.
        }
    }

    /** Behind {@link TelemetryRegistry#stop}. */
    @SuppressWarnings("PMD.NonThreadSafeSingleton")
    static void stop() {
        if (!RUNNING.compareAndSet(true, false)) {
            return;
        }
        // Set before tearing anything down so producers stop feeding the ring as early
        // as possible; recordAccess discards from here on.
        STOPPED.set(true);
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM shutdown in progress — hook cannot be removed, which is fine.
                shutdownHook = null;
            }
            shutdownHook = null;
        }
        if (drainExecutor != null) {
            drainExecutor.shutdown();
            try {
                drainExecutor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            drainExecutor = null;
        }
        drainOnce(); // final flush
    }

    /**
     * {@link #drainOnce()}, then tells the callback the flush it asked for is complete, on the
     * drain thread as every callback method runs (#740). Only a requested flush settles: the
     * periodic drain runs while producers are still running, and settling there would close a
     * speculation whose validation had not been published yet.
     *
     * @param published how many events had been published when the flush was asked for
     */
    private static void drainAndSettle(long published) {
        boolean drained = drainOnce();
        // A slot that a thread has claimed and not written ends a drain, and what others published after it stays behind. That
        // thread is between two instructions, so it is only a matter of its getting the processor again (#2384).
        long since = System.nanoTime();
        while (drained && BUFFER.drainedCount() < published && System.nanoTime() - since < UNWRITTEN_TIMEOUT_NANOS) {
            LockSupport.parkNanos(20_000L);
            drained = drainOnce();
        }
        TelemetryEventBuffer.DrainCallback cb = drainCallback;
        if (cb == null) {
            return;
        }
        try {
            cb.onFlush();
        } catch (RuntimeException | StackOverflowError ignored) { // NOPMD EmptyCatchBlock - same containment rule as drainOnce
            // Best-effort like the drain itself: a failing consumer must not fail the flush.
        }
        // What the drain consumed, not what producers claimed: a slot claimed and not yet written
        // is not drained, and the next flush must still come for it.
        settledThrough = BUFFER.drainedCount();
    }

    /**
     * How many events had been drained when the last requested flush settled, {@code -1} before
     * the first (#2054). Written on the drain thread after the callback's {@code onFlush}, so a
     * caller that reads it also sees what that flush did.
     */
    private static volatile long settledThrough = -1;

    /**
     * Delivers each drained event to the callback installed when that event is drained, not the
     * one installed when the drain began. A drain runs until the ring is empty, so one that read
     * the callback once and was then preempted gave every event the next run published meanwhile
     * to the callback that run had replaced, and the run's detectors never saw them
     * (VolatilePublicationWeavingTest silent on CI, 2026-10-08). Read per event, the callback is
     * the one whose installation happened before the producer published: the run installs its
     * bridge, then starts the threads whose events it wants, and the drain acquires each event.
     */
    private static final TelemetryEventBuffer.DrainCallback CURRENT = new TelemetryEventBuffer.DrainCallback() {
        @Override
        public void onEvent(long threadId, @Nullable String targetField, boolean isWrite) {
            TelemetryEventBuffer.DrainCallback cb = drainCallback;
            if (cb != null) {
                cb.onEvent(threadId, targetField, isWrite);
            }
        }

        @Override
        public void onEvent(long threadId, @Nullable String targetField, boolean isWrite,
                            long lockFingerprint, boolean volatileField, int constantTag,
                            int identity, boolean afterVolatileRead, int ownMonitor,
                            int methodMonitor, int storedIdentity, @Nullable Object receiver,
                            HappensBefore.@Nullable Stamp stamp, long round) {
            TelemetryEventBuffer.DrainCallback cb = drainCallback;
            if (cb != null) {
                cb.onEvent(threadId, targetField, isWrite, lockFingerprint, volatileField, constantTag,
                        identity, afterVolatileRead, ownMonitor, methodMonitor, storedIdentity,
                        receiver, stamp, round);
            }
        }
    };

    /** {@return whether the callback took each event it was given} */
    private static boolean drainOnce() {
        try {
            BUFFER.drain(CURRENT);
            return true;
        } catch (RuntimeException | StackOverflowError ignored) { // NOPMD EmptyCatchBlock — best-effort drain must survive a misbehaving callback
            // scheduleAtFixedRate cancels all future executions if the task throws;
            // telemetry is best-effort, so swallow and keep the periodic drainer alive.
            // StackOverflowError is included (same containment rule as DetectorRegistry
            // .ifIssue): callbacks feed detector code that accumulates user-driven state,
            // and one blown stack must not kill the drain for the rest of the JVM —
            // undrained events would then stall every instrumented thread at the buffer.
            return false;
        }
    }
}
