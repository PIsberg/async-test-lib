package se.deversity.asynctest.diagnostics;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;

/** What a pool's own class and queue say about how it takes a task, for the detectors that judge one. */
final class ThreadPools {

    /** Whether a pool class runs a command through the JDK's own {@code execute}. */
    private static final ClassValue<Boolean> JDK_EXECUTE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("execute", Runnable.class).getDeclaringClass() == ThreadPoolExecutor.class;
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
     * does, and its queue is the JDK's, whose {@code offer} does what it says and runs no user code.
     */
    static boolean worksAsTheJdkDocuments(ThreadPoolExecutor pool) {
        return JDK_EXECUTE.get(pool.getClass())
                && pool.getQueue().getClass().getName().startsWith("java.util.concurrent.");
    }

    /** {@return whether {@code queue} never refuses a task in practice}, so its pool never sees itself full */
    static boolean isUnbounded(BlockingQueue<Runnable> queue) {
        return (long) queue.remainingCapacity() + queue.size() > Integer.MAX_VALUE / 2;
    }
}
