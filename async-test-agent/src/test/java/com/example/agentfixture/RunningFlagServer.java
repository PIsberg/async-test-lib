package com.example.agentfixture;

/**
 * A run loop with a running flag (#2262). {@link #serve} sets the flag as it starts, so a
 * {@link #stop()} between the launch and that store is undone; {@link #startThenServe} sets it before
 * the launch, so the same stop is seen. Both loops are bounded, so a lost stop ends the test instead
 * of hanging it.
 */
public class RunningFlagServer {

    private volatile boolean running;

    /** Asks the loop to end. */
    public void stop() {
        running = false;
    }

    /** {@return how many passes the loop made before it saw a stop, at most {@code limit}} */
    private int serve(int limit) {
        running = true;
        return loop(limit);
    }

    private int loop(int limit) {
        int passes = 0;
        while (running && passes < limit) {
            passes++;
            Thread.onSpinWait();
        }
        return passes;
    }

    /**
     * {@return how many passes the loop made} Launches a loop that waits 20 ms and then sets its own
     * running flag, and stops it meanwhile. The thread starts here, in woven code, so the run follows it.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting for the loop
     */
    public static int stopBeforeTheLoopSetsItsFlag() throws InterruptedException {
        RunningFlagServer server = new RunningFlagServer();
        int[] passes = new int[1];
        Thread loop = new Thread(() -> {
            if (pausedBriefly()) {
                passes[0] = server.serve(1_000);
            }
        });
        loop.start();
        server.stop();
        loop.join();
        return passes[0];
    }

    /**
     * {@return how many passes the loop made} The fixed twin: the flag is set before the launch.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting for the loop
     */
    public static int startThenServe() throws InterruptedException {
        RunningFlagServer server = new RunningFlagServer();
        int[] passes = new int[1];
        server.running = true;
        Thread loop = new Thread(() -> {
            if (pausedBriefly()) {
                passes[0] = server.loop(1_000);
            }
        });
        loop.start();
        server.stop();
        loop.join();
        return passes[0];
    }

    /**
     * {@return how many passes the loop made} A restart: the stop of the last life, twice, then a loop
     * launched after it that sets its flag as it starts.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting for the loop
     */
    public static int stopThenLaunchAgain() throws InterruptedException {
        RunningFlagServer server = new RunningFlagServer();
        int[] passes = new int[1];
        server.stop();
        server.stop();
        Thread loop = new Thread(() -> passes[0] = server.serve(1_000));
        loop.start();
        loop.join();
        return passes[0];
    }

    /** {@return whether the calling thread slept its 20 ms} The stop runs meanwhile, and nothing orders it. */
    private static boolean pausedBriefly() {
        try {
            Thread.sleep(20);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
