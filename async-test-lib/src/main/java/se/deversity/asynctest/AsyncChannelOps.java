package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.NioAsyncChannelConcurrencyDetector;

import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Completions of the asynchronous channel operations the agent wove (#2190).
 *
 * <p>An operation submitted with a {@code CompletionHandler} completes when the JDK calls the
 * handler, so the woven call passes a {@link Completing} handler that records the completion and
 * then calls the user's. The wrapping happens inside the hook, after the woven call site handed its
 * arguments over, so the call site stays stack-neutral and the user's code never sees the wrapper.
 * The completion is recorded before the user's handler runs, so a write the handler chains is
 * judged against a channel with nothing pending, and the handler's thread receives the submitting
 * thread's happens-before stamp first, since the JDK runs the handler after the submission: a write
 * the handler chains is then ordered after the one that completed, not an unordered submission.
 *
 * <p>An operation submitted for a {@code Future} has no callback. Its future is queued here and
 * swept at the next woven asynchronous call and, once any was submitted, at the next woven
 * {@code ByteBuffer} call: a future found done is recorded as completed then, before the call that
 * swept it is judged. An operation still not done at that point is still pending, which is the
 * finding. Each operation keeps the detector of the run that submitted it, since the JDK completes
 * it on a pool thread that works for no run. At most {@value #MAX_QUEUED} futures are queued; past
 * that a submission is recorded as completed at once rather than left pending for ever, so an
 * overflow can hide a finding but never invent one.
 */
final class AsyncChannelOps {

    /** Futures queued for a sweep at once; past it a submission is not tracked to completion. */
    static final int MAX_QUEUED = 4096;

    private static final Queue<Op> QUEUED = new ConcurrentLinkedQueue<>();

    private static final AtomicInteger SIZE = new AtomicInteger();

    /**
     * Held across a sweep, so a future one thread has taken off the queue is recorded as completed
     * before any other sweep returns: without it, a submission swept while another thread was
     * between the two found the finished operation neither queued nor completed, and reported an
     * overlap with it. A lock, not a monitor, so a virtual thread sweeping on JDK 21 is not pinned.
     */
    private static final ReentrantLock SWEEPING = new ReentrantLock();

    /** Set once any asynchronous operation was woven, so a buffer call before then costs one read. */
    private static volatile boolean seen;

    private AsyncChannelOps() {
    }

    /** {@return whether any woven asynchronous operation was submitted in this JVM} */
    static boolean seen() {
        return seen;
    }

    /**
     * Records a submission, sweeping finished futures first.
     *
     * @param detector the run's detector; {@code null} records nothing
     * @param channel  the channel the operation was submitted on, matched by identity
     * @param write    whether it is a write
     * @param buffer   the buffer handed over; {@code null} records nothing
     */
    static void submit(@Nullable NioAsyncChannelConcurrencyDetector detector, Object channel, boolean write,
            @Nullable ByteBuffer buffer) {
        seen = true;
        sweep();
        if (detector == null) {
            return;
        }
        if (write) {
            detector.recordWovenWrite(channel, buffer);
        } else {
            detector.recordWovenRead(channel, buffer);
        }
    }

    /**
     * Queues the future of a submitted operation for a later sweep.
     *
     * @param detector the run's detector the submission was recorded in
     * @param channel  the channel the operation was submitted on, matched by identity
     * @param buffer   the buffer handed over
     * @param future   the future the JDK returned
     */
    static void track(@Nullable NioAsyncChannelConcurrencyDetector detector, Object channel,
            @Nullable ByteBuffer buffer, Future<?> future) {
        if (detector == null || buffer == null) {
            return;
        }
        if (future.isDone()) {
            detector.recordCompleted(channel, buffer);
            return;
        }
        if (SIZE.incrementAndGet() > MAX_QUEUED) {
            SIZE.decrementAndGet();
            detector.recordCompleted(channel, buffer);
            return;
        }
        QUEUED.add(new Op(detector, channel, buffer, future));
    }

    /** Records every queued future that is done as completed, and drops it. */
    static void sweep() {
        if (SIZE.get() == 0) {
            return;
        }
        SWEEPING.lock();
        try {
            Iterator<Op> it = QUEUED.iterator();
            while (it.hasNext()) {
                Op op = it.next();
                if (op.future.isDone()) {
                    it.remove();
                    op.detector.recordCompleted(op.channel, op.buffer);
                    // Only now: a sweep that reads zero skips the lock, so it must not read zero
                    // while a completion is still being recorded.
                    SIZE.decrementAndGet();
                }
            }
        } finally {
            SWEEPING.unlock();
        }
    }

    /**
     * {@return {@code handler} wrapped so that its operation's completion is recorded first, or
     * {@code handler} itself when nothing is recorded}
     */
    static <V, A> CompletionHandler<V, ? super A> completing(@Nullable NioAsyncChannelConcurrencyDetector detector,
            Object channel, @Nullable ByteBuffer buffer, CompletionHandler<V, ? super A> handler) {
        if (detector == null || buffer == null) {
            return handler;
        }
        return new Completing<>(detector, channel, buffer, handler, HappensBefore.handOff());
    }

    private record Op(NioAsyncChannelConcurrencyDetector detector, Object channel, ByteBuffer buffer,
            Future<?> future) {
    }

    /** Records the completion, then hands it to the user's handler unchanged. */
    private static final class Completing<V, A> implements CompletionHandler<V, A> {

        private final NioAsyncChannelConcurrencyDetector detector;
        private final Object channel;
        private final ByteBuffer buffer;
        private final CompletionHandler<V, ? super A> delegate;
        private final HappensBefore.Stamp submitted;

        Completing(NioAsyncChannelConcurrencyDetector detector, Object channel, ByteBuffer buffer,
                CompletionHandler<V, ? super A> delegate, HappensBefore.Stamp submitted) {
            this.detector = detector;
            this.channel = channel;
            this.buffer = buffer;
            this.delegate = delegate;
            this.submitted = submitted;
        }

        @Override
        public void completed(V result, A attachment) {
            HappensBefore.receive(submitted);
            detector.recordCompleted(channel, buffer);
            delegate.completed(result, attachment);
        }

        @Override
        public void failed(Throwable exc, A attachment) {
            HappensBefore.receive(submitted);
            detector.recordCompleted(channel, buffer);
            delegate.failed(exc, attachment);
        }
    }
}
