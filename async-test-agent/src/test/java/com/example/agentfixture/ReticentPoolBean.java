package com.example.agentfixture;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Plain code over a pool that keeps its queue, its handler, its sizes and its state to itself: each getter throws, as one
 * that guards an invariant does, and nothing here calls one. Whoever does is in {@link #ASKED}, also when what it threw was
 * caught (#2295).
 */
public class ReticentPoolBean {

    /** Who asked the pool for what: the getter and the nearest callers. */
    public static final Queue<String> ASKED = new ConcurrentLinkedQueue<>();

    static final class ReticentPool extends ThreadPoolExecutor {

        private final boolean built;

        ReticentPool(int threads, BlockingQueue<Runnable> queue, RejectedExecutionHandler handler) {
            super(threads, threads, 1, TimeUnit.SECONDS, queue, handler);
            built = true;
        }

        /** The JDK's own code may ask, as its policies and its workers do. */
        private <T> T ifTheJdkAsks(T answer) {
            if (!built) {
                return answer;
            }
            List<String> callers = StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::toString)
                    .filter(frame -> !frame.contains("ReticentPool.")).limit(5).toList());
            if (!callers.isEmpty() && callers.get(0).startsWith("java.base/")) {
                return answer;
            }
            ASKED.add(callers.toString());
            throw new UnsupportedOperationException("this pool keeps that to itself");
        }

        @Override
        public BlockingQueue<Runnable> getQueue() {
            return ifTheJdkAsks(super.getQueue());
        }

        @Override
        public RejectedExecutionHandler getRejectedExecutionHandler() {
            return ifTheJdkAsks(super.getRejectedExecutionHandler());
        }

        @Override
        public int getCorePoolSize() {
            return ifTheJdkAsks(super.getCorePoolSize());
        }

        @Override
        public int getMaximumPoolSize() {
            return ifTheJdkAsks(super.getMaximumPoolSize());
        }

        @Override
        public int getPoolSize() {
            return ifTheJdkAsks(super.getPoolSize());
        }

        @Override
        public int getActiveCount() {
            return ifTheJdkAsks(super.getActiveCount());
        }

        @Override
        public long getCompletedTaskCount() {
            return ifTheJdkAsks(super.getCompletedTaskCount());
        }

        @Override
        public long getTaskCount() {
            return ifTheJdkAsks(super.getTaskCount());
        }

        @Override
        public boolean isShutdown() {
            return ifTheJdkAsks(super.isShutdown());
        }

        @Override
        public boolean isTerminating() {
            return ifTheJdkAsks(super.isTerminating());
        }

        @Override
        public boolean isTerminated() {
            return ifTheJdkAsks(super.isTerminated());
        }
    }

    /** What a pool throws that says no more than that it refused. */
    static final class Refused extends RejectedExecutionException {

        private static final long serialVersionUID = 1L;

        @Override
        public StackTraceElement[] getStackTrace() {
            ASKED.add("getStackTrace by " + StackWalker.getInstance().walk(frames -> frames
                    .map(StackWalker.StackFrame::toString).skip(1).limit(5).toList()));
            throw new UnsupportedOperationException("this exception keeps that to itself");
        }
    }

    private int inReticentPool;
    private int inOpenPool;

    /** Every way to hand a pool a task, and one that waits for another of the same pool. */
    public int runsTasks() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        ReticentPool pool = new ReticentPool(2, new LinkedBlockingQueue<>(), new ThreadPoolExecutor.AbortPolicy());
        try {
            CountDownLatch done = new CountDownLatch(1);
            pool.execute(() -> {
                ran.incrementAndGet();
                done.countDown();
            });
            done.await();
            pool.submit(() -> {
                ran.incrementAndGet();
            }).get();
            Callable<Integer> counting = ran::incrementAndGet;
            for (Future<Integer> future : pool.invokeAll(List.of(counting, counting))) {
                future.get();
            }
            pool.submit(() -> pool.submit(counting).get()).get();
        } finally {
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
        return ran.get();
    }

    /** A full pool under each kind of handler; {@return how many tasks ran or were refused} */
    public int refusesTasks() throws Exception {
        int accounted = 0;
        AtomicInteger handled = new AtomicInteger();
        List<RejectedExecutionHandler> handlers = List.of(new ThreadPoolExecutor.CallerRunsPolicy(),
                new ThreadPoolExecutor.DiscardPolicy(), (task, pool) -> handled.incrementAndGet(),
                (task, pool) -> {
                    throw new Refused();
                });
        for (RejectedExecutionHandler handler : handlers) {
            ReticentPool pool = new ReticentPool(1, new ArrayBlockingQueue<>(1), handler);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch busy = new CountDownLatch(1);
            AtomicInteger ran = new AtomicInteger();
            try {
                pool.execute(() -> {
                    busy.countDown();
                    try {
                        held.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                busy.await();
                Runnable queued = ran::incrementAndGet;
                pool.execute(queued);
                try {
                    pool.submit(ran::incrementAndGet);
                } catch (Refused refused) {
                    accounted++;
                }
                accounted += pool.remove(queued) ? 1 : 0;
            } finally {
                held.countDown();
                pool.shutdown();
                pool.awaitTermination(30, TimeUnit.SECONDS);
            }
            accounted += ran.get();
        }
        return accounted + handled.get();
    }

    /** A subclass that answers as the JDK does: what is found in its tasks is to be found in the other's. */
    static final class OpenPool extends ThreadPoolExecutor {
        OpenPool() {
            super(2, 2, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }
    }

    /** A race between two tasks of such a pool, which is no less a race. */
    public void racesInTheReticentPool() throws Exception {
        twice(new ReticentPool(2, new LinkedBlockingQueue<>(), new ThreadPoolExecutor.AbortPolicy()), () -> inReticentPool++);
    }

    /** The same in the other. */
    public void racesInTheOpenPool() throws Exception {
        twice(new OpenPool(), () -> inOpenPool++);
    }

    private static void twice(ThreadPoolExecutor pool, Runnable step) throws Exception {
        try {
            CountDownLatch both = new CountDownLatch(2);
            CountDownLatch done = new CountDownLatch(2);
            Runnable race = () -> {
                both.countDown();
                try {
                    both.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                for (int i = 0; i < 50; i++) {
                    step.run();
                }
                done.countDown();
            };
            pool.execute(race);
            pool.execute(race);
            done.await();
        } finally {
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }
}
