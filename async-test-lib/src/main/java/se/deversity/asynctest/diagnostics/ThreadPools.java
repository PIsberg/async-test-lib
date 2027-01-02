package se.deversity.asynctest.diagnostics;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;

/** What a pool's own class and queue say about how it takes a task, for the detectors that judge one. */
final class ThreadPools {

    /** What the detectors ask a pool for. */
    private static final List<String> ASKED = List.of("getQueue", "getRejectedExecutionHandler", "getCorePoolSize",
            "getMaximumPoolSize", "getPoolSize", "getLargestPoolSize", "getActiveCount", "getCompletedTaskCount",
            "isShutdown", "isTerminated");

    /** Whether a pool class runs a command through the JDK's own {@code execute} and answers for itself as the JDK does. */
    private static final ClassValue<Boolean> THE_JDKS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                if (type.getMethod("execute", Runnable.class).getDeclaringClass() != ThreadPoolExecutor.class) {
                    return false;
                }
                for (String asked : ASKED) {
                    if (type.getMethod(asked).getDeclaringClass() != ThreadPoolExecutor.class) {
                        return false;
                    }
                }
                return true;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    private ThreadPools() {
    }

    /**
     * {@return whether {@code pool} queues, starts threads and rejects as {@link ThreadPoolExecutor}
     * documents}: its class does not override {@code execute}, as {@code ScheduledThreadPoolExecutor}
     * does, and its queue is the JDK's, whose {@code offer} does what it says and runs no user code. Nor does it
     * override a getter a detector asks: one of the program's own may throw, or say what is not so (#2295). Ask
     * this first.
     */
    static boolean worksAsTheJdkDocuments(ThreadPoolExecutor pool) {
        return THE_JDKS.get(pool.getClass())
                && pool.getQueue().getClass().getName().startsWith("java.util.concurrent.");
    }

    /** {@return whether {@code pool} leaves the getter {@code asked} to the JDK, so asking runs no code of the program's} */
    static boolean answersAsTheJdk(ThreadPoolExecutor pool, String asked) {
        try {
            return pool.getClass().getMethod(asked).getDeclaringClass() == ThreadPoolExecutor.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** {@return whether {@code queue} never refuses a task in practice}, so its pool never sees itself full */
    static boolean isUnbounded(BlockingQueue<Runnable> queue) {
        return (long) queue.remainingCapacity() + queue.size() > Integer.MAX_VALUE / 2;
    }
}
