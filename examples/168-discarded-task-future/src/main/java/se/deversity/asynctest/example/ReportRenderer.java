package se.deversity.asynctest.example;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Renders reports on a small pool with a short queue.
 *
 * <p>{@link #discarding} was built with {@code DiscardPolicy} so that a burst of requests would not
 * throw. Under a burst the pool drops tasks, {@link #render} still returns a future, and the request
 * thread waits on it for ever. {@link #callerRuns} is the fix: the request thread renders the report
 * the pool has no room for.
 */
public final class ReportRenderer implements AutoCloseable {

    /** Told of each submission, so a test can watch. */
    public interface Probe {
        Probe NONE = (pool, report) -> { };

        void submitted(ThreadPoolExecutor pool, Future<String> report);
    }

    private final ThreadPoolExecutor pool;
    private final Probe probe;

    private ReportRenderer(int threads, int queued, RejectedExecutionHandler whenFull, Probe probe) {
        this.pool = new ThreadPoolExecutor(threads, threads, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queued), whenFull);
        this.probe = probe;
    }

    /** The bug: a full pool drops the report and says nothing. */
    public static ReportRenderer discarding(int threads, int queued, Probe probe) {
        return new ReportRenderer(threads, queued, new ThreadPoolExecutor.DiscardPolicy(), probe);
    }

    /** The fix: a full pool leaves the report to the thread that asked for it. */
    public static ReportRenderer callerRuns(int threads, int queued, Probe probe) {
        return new ReportRenderer(threads, queued, new ThreadPoolExecutor.CallerRunsPolicy(), probe);
    }

    public Future<String> render(Callable<String> report) {
        Future<String> rendered = pool.submit(report);
        probe.submitted(pool, rendered);
        return rendered;
    }

    @Override
    public void close() throws InterruptedException {
        pool.shutdown();
        pool.awaitTermination(10, TimeUnit.SECONDS);
    }
}
