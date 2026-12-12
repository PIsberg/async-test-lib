package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;

/**
 * Internal: one thread dump for every detector read of one analysis pass (#1830).
 *
 * <p>{@link DeadlockDetector} and {@link StaticInitDeadlockDetector} each read the JVM's JSON
 * thread dump at the end of a run, a file written and read back for 3 to 6 ms. While a sweep is
 * open, the first read on the opening thread takes the dump and the others share it; a second
 * sample that must be later than the first takes a fresh one. Outside a sweep every read takes its
 * own, so no later pass sees a stale dump. Opened by the registry around its analysis; not part of
 * the stable public API.
 *
 * @since 1.15.2
 */
@API(status = API.Status.INTERNAL, since = "1.15.2")
public final class ThreadDumpSweep implements AutoCloseable {

    private final boolean opened;
    private final Thread opener = Thread.currentThread();

    private ThreadDumpSweep(boolean opened) {
        this.opened = opened;
    }

    /**
     * {@return a sweep on the calling thread; a nested one shares the outer sweep and closes nothing}
     */
    public static ThreadDumpSweep open() {
        return new ThreadDumpSweep(VirtualThreadLockGraph.openSweep());
    }

    /** Ends the sweep this call opened, if it opened one; on another thread it ends nothing. */
    @Override
    @SuppressWarnings("ReferenceEquality") // the opening thread itself
    public void close() {
        if (opened && opener == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - the opening thread
            VirtualThreadLockGraph.closeSweep();
        }
    }
}
