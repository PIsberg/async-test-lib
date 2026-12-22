package com.example.agentfixture;

/**
 * A run loop with a stop flag (#2046). {@link #serveClearing} clears the flag as it starts, as
 * Thrift's {@code TThreadPoolServer.preServe} and Angus Mail's {@code IdleManager.select} do, so a
 * {@link #stop()} that ran first is undone; {@link #serveKeeping} leaves it alone. Both loops are
 * bounded so a lost stop ends the test instead of hanging it.
 */
public class LostStopServer {

    private volatile boolean stopped;

    /** Asks the loop to end. */
    public void stop() {
        stopped = true;
    }

    /**
     * {@return how many passes the loop made before it saw a stop, at most {@code limit}}
     *
     * @param limit the most passes to make
     */
    public int serveClearing(int limit) {
        stopped = false;
        return loop(limit);
    }

    /**
     * {@return how many passes the loop made before it saw a stop, at most {@code limit}}
     *
     * @param limit the most passes to make
     */
    public int serveKeeping(int limit) {
        return loop(limit);
    }

    /**
     * {@return how many passes the loop made} Starts the loop on a new thread that waits 20 ms before
     * it begins, calls {@link #stop()} on the calling thread meanwhile, and waits for the loop to end.
     * The thread starts here, in woven code, so the run follows it.
     *
     * @param clearing whether the loop clears the stop flag as it starts
     * @throws InterruptedException if the calling thread is interrupted while waiting for the loop
     */
    public static int stopBeforeTheLoopStarts(boolean clearing) throws InterruptedException {
        LostStopServer server = new LostStopServer();
        int[] passes = new int[1];
        Thread loop = new Thread(() -> {
            try {
                Thread.sleep(20); // the stop below runs first, with nothing ordering it before the loop
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            passes[0] = clearing ? server.serveClearing(1_000) : server.serveKeeping(1_000);
        });
        loop.start();
        server.stop();
        loop.join();
        return passes[0];
    }

    /**
     * {@return how many passes the loop made} Calls {@link #stop()}, then starts a loop that clears
     * the flag as it starts, and waits for it: a restart the start orders after the stop, which loses
     * nothing the run could have reached.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting for the loop
     */
    public static int stopThenStartTheLoop() throws InterruptedException {
        LostStopServer server = new LostStopServer();
        int[] passes = new int[1];
        server.stop();
        Thread loop = new Thread(() -> passes[0] = server.serveClearing(1_000));
        loop.start();
        loop.join();
        return passes[0];
    }

    private int loop(int limit) {
        int passes = 0;
        while (!stopped && passes < limit) {
            passes++;
            Thread.onSpinWait();
        }
        return passes;
    }
}
