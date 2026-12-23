package com.example.agentfixture;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;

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

    /**
     * Thrift's {@code serve()} shape (#2261): {@code preServe()} clears the flag and returns, then
     * {@code execute()} tests it once and, seeing no stop, blocks in what stands for {@code accept()},
     * here a 300 ms park, so a stop that ran first is lost while the loop sits blocked.
     *
     * @param tested counted down once the flag has been tested
     */
    public void serveClearingThenBlock(CountDownLatch tested) {
        preServe();
        execute(tested);
    }

    /** TThreadPoolServer 0.13 and later: the clear is in a helper that returns. */
    private void preServe() {
        stopped = false;
    }

    /** One test of the flag, then a blocking accept(). */
    private void execute(CountDownLatch tested) {
        boolean stop = stopped;
        tested.countDown();
        if (!stop) {
            LockSupport.parkNanos(300_000_000L); // accept()
        }
    }

    /**
     * Starts {@link #serveClearingThenBlock} on a new thread that waits 20 ms first, calls
     * {@link #stop()} meanwhile, and returns once the loop has tested its flag, so the round ends with
     * the loop blocked.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public static void stopBeforeTheBlockingLoop() throws InterruptedException {
        LostStopServer server = new LostStopServer();
        CountDownLatch tested = new CountDownLatch(1);
        Thread loop = new Thread(() -> {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            server.serveClearingThenBlock(tested);
        });
        loop.start();
        server.stop();
        tested.await();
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
