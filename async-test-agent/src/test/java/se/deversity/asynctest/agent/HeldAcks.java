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
 * publish through: 5 timed out instead of 6 on a loaded CI runner (PR #2161).
 *
 * <p>Holding them until the round is queued was not enough (5 of 6 again on JDK 21 in PR #2203): the
 * pass that fills the window can re-arm one more pass while the round's last publish returns, and an
 * acknowledgement released then still reaches the loop first. So nothing is released until the
 * window's two acknowledgements have both arrived: every publisher re-arms its pass before it hands
 * over the acknowledgements of the messages that pass sent, so the re-armed pass is then already
 * queued on the loop, ahead of any acknowledgement, and finds the window full.
 */
final class HeldAcks implements Executor {

    private final ExecutorService thread = Executors.newSingleThreadExecutor();
    private final CountDownLatch firstRound;

    /** The window every abandoned-drain publisher is built with. */
    private static final int WINDOW = 2;

    private final CountDownLatch windowSent = new CountDownLatch(WINDOW);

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
        windowSent.countDown(); // on the loop, after the pass that sent this message re-armed the next
        thread.execute(() -> {
            try {
                if (!firstRound.await(10, TimeUnit.SECONDS) || !windowSent.await(10, TimeUnit.SECONDS)) {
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
