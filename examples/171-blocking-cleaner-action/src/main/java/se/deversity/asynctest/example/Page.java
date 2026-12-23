package se.deversity.asynctest.example;

import java.lang.ref.Cleaner;
import java.util.concurrent.CountDownLatch;

/**
 * A page of native memory, freed when it is closed or, if its owner forgot, when it is collected.
 *
 * <p>{@link #freedAfterTheFlush} waits in its Cleaner action for the page to be written out. All pages
 * share one Cleaner and a Cleaner has one thread, so one slow flush keeps the memory of every
 * other dropped page. {@link #freedAtOnce} is the fix: the action only frees, and {@link #close()}
 * does the waiting on the owner's thread.
 */
public final class Page implements AutoCloseable {

    /** Told before the action blocks, so a test can watch. */
    public interface Probe {
        Probe NONE = operation -> { };

        void blocking(String operation);
    }

    private static final Cleaner CLEANER = Cleaner.create();

    private final CountDownLatch flushed;
    private final Cleaner.Cleanable memory;

    private Page(CountDownLatch flushed, Runnable release) {
        this.flushed = flushed;
        this.memory = CLEANER.register(this, release);
    }

    /** The bug: the action waits on the Cleaner's only thread. */
    public static Page freedAfterTheFlush(CountDownLatch flushed, Runnable free, Probe probe) {
        return new Page(flushed, () -> {
            probe.blocking("CountDownLatch.await");
            try {
                flushed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            free.run();
        });
    }

    /** The fix: the action frees and returns. */
    public static Page freedAtOnce(CountDownLatch flushed, Runnable free) {
        return new Page(flushed, free);
    }

    /** Waits for the flush, then frees, both on the caller's thread. */
    @Override
    public void close() throws InterruptedException {
        flushed.await();
        memory.clean();
    }
}
