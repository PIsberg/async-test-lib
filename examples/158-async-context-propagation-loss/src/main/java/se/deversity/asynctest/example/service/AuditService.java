package se.deversity.asynctest.example.service;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Writes an audit line for each request, on a background pool so the request does not wait.
 *
 * <p>The tenant lives in {@link #TENANT}, bound by the request thread. {@link #plain} hands the
 * audit task to the pool as it is, so the pool thread reads a tenant it never had.
 * {@link #propagating} captures the tenant at submission and restores it around the task, which is
 * what a context-propagating executor wrapper does.
 */
public final class AuditService {

    /** The request's tenant, bound by the thread handling the request. */
    public static final ThreadLocal<String> TENANT = new ThreadLocal<>();

    /** Told at each hand-off and each read of the tenant inside the task. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * A task is being handed to the pool by the request thread.
         *
         * @param handOff names this hand-off
         */
        default void handingOff(Object handOff) { }

        /**
         * The task is reading the tenant on the pool thread.
         *
         * @param handOff the hand-off it came from
         */
        default void reading(Object handOff) { }
    }

    private final ExecutorService pool;
    private final boolean propagate;
    private final Probe probe;
    private final Queue<String> lines = new ConcurrentLinkedQueue<>();

    private AuditService(ExecutorService pool, boolean propagate, Probe probe) {
        this.pool = pool;
        this.propagate = propagate;
        this.probe = probe;
    }

    /**
     * @param pool  the background pool
     * @param probe where a test watches
     * @return a service that hands tasks over as they are
     */
    public static AuditService plain(ExecutorService pool, Probe probe) {
        return new AuditService(pool, false, probe);
    }

    /**
     * @param pool  the background pool
     * @param probe where a test watches
     * @return a service that restores the submitter's tenant around each task
     */
    public static AuditService propagating(ExecutorService pool, Probe probe) {
        return new AuditService(pool, true, probe);
    }

    /** @return every audit line written */
    public Queue<String> lines() {
        return lines;
    }

    /**
     * Audits {@code action} for the current request's tenant, waiting for the line to be written.
     *
     * @param action what the request did
     */
    public void audit(String action) {
        Object handOff = new Object();
        probe.handingOff(handOff);
        String captured = TENANT.get();
        Runnable task = () -> {
            probe.reading(handOff);
            lines.add(TENANT.get() + ":" + action);
        };
        Runnable submitted = !propagate ? task : () -> {
            TENANT.set(captured);
            try {
                task.run();
            } finally {
                TENANT.remove();
            }
        };
        try {
            pool.submit(submitted).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
