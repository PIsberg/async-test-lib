package se.deversity.asynctest.agent;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The acknowledgement thread of a stalled publisher in the abandoned-drain tests, holding every
 * acknowledgement until the first round's publishes are all queued.
 *
 * <p>The stall these tests reproduce is a window filled before anything frees it. A first drain pass
 * that ran before the round's later publishes were queued sent fewer than the window, and an
 * acknowledgement could then reach the loop ahead of the re-armed pass, free a slot and let a third
 * publish through: 5 timed out instead of 6 on a loaded CI runner (PR #2161). With the
 * acknowledgements held, the window is full whenever a pass looks, whatever the interleaving.
 */
final class HeldAcks implements Executor {

    private final ExecutorService thread = Executors.newSingleThreadExecutor();
    private final CountDownLatch firstRound;

    /** @param publishes how many publishes the first round makes, one per worker */
    HeldAcks(int publishes) {
        this.firstRound = new CountDownLatch(publishes);
    }

    /**
     * Counts a publish that has returned, so its message is queued and counted.
     *
     * @param acked the future the publish returned
     * @param <T>   its type
     * @return {@code acked}, to wait on
     */
    <T> T published(T acked) {
        firstRound.countDown();
        return acked;
    }

    @Override
    public void execute(Runnable ack) {
        thread.execute(() -> {
            try {
                if (!firstRound.await(10, TimeUnit.SECONDS)) {
                    return; // the round never filled: deliver nothing, and the counts fail the test
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            ack.run();
        });
    }

    /** Stops the acknowledgement thread. */
    void shutdownNow() {
        thread.shutdownNow();
    }
}
