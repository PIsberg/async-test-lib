package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * What an executor of the JDK's is made of, read for the hooks around it without running code of the program's. A pool's
 * getters may be overridden: one that throws, to keep the queue from its callers, made a correct {@code execute} throw, and
 * one may answer with a copy (#2295). What no getter gives is read from the JDK's own field.
 */
final class PoolParts {

    /**
     * {@code Executors$DelegatedExecutorService}'s private {@code e} field, the executor every
     * wrapper an {@code Executors} factory builds forwards to (#1269).
     */
    private static final JdkField DELEGATE =
            new JdkField("java.util.concurrent.Executors$DelegatedExecutorService", "e", ExecutorService.class);

    /** {@code ExecutorCompletionService}'s private {@code executor} field, where it hands its tasks (#2290). */
    private static final JdkField COMPLETION_EXECUTOR =
            new JdkField("java.util.concurrent.ExecutorCompletionService", "executor", Executor.class);

    /** Its private {@code completionQueue} field, where it puts the futures of the tasks that ended. */
    private static final JdkField COMPLETION_QUEUE =
            new JdkField("java.util.concurrent.ExecutorCompletionService", "completionQueue", BlockingQueue.class);

    /** {@code ThreadPoolExecutor}'s private {@code workQueue} field, for a pool with a {@code getQueue()} of its own. */
    private static final JdkField WORK_QUEUE =
            new JdkField("java.util.concurrent.ThreadPoolExecutor", "workQueue", BlockingQueue.class);

    /** Its private {@code handler} field, for a pool with a {@code getRejectedExecutionHandler()} of its own. */
    private static final JdkField REJECTION_HANDLER =
            new JdkField("java.util.concurrent.ThreadPoolExecutor", "handler", RejectedExecutionHandler.class);

    /**
     * Which getters a class of pool leaves to the JDK. One of the program's own is not called: it may throw, to keep the queue
     * from its callers, and then a correct {@code execute} threw, or answer with a copy (#2295).
     */
    private record JdkGetters(boolean queue, boolean handler, boolean sizes) { }

    private static final ClassValue<JdkGetters> GETTERS = new ClassValue<>() {
        @Override
        protected JdkGetters computeValue(Class<?> type) {
            return new JdkGetters(FinishedFutures.isTheJdks(type, "getQueue"),
                    FinishedFutures.isTheJdks(type, "getRejectedExecutionHandler"),
                    FinishedFutures.isTheJdks(type, "getCorePoolSize") && FinishedFutures.isTheJdks(type, "getMaximumPoolSize"));
        }
    };

    /** {@return the queue {@code pool} takes its tasks from, or {@code null} if only the program's own code can say} */
    @SuppressWarnings("unchecked") // what the field is declared as
    static @Nullable BlockingQueue<Runnable> queueOf(ThreadPoolExecutor pool) {
        return GETTERS.get(pool.getClass()).queue() ? pool.getQueue() : (BlockingQueue<Runnable>) WORK_QUEUE.of(pool);
    }

    /** {@return the handler {@code pool} hands a refused task to, or {@code null} if only the program's own code can say} */
    static @Nullable RejectedExecutionHandler handlerOf(ThreadPoolExecutor pool) {
        return GETTERS.get(pool.getClass()).handler() ? pool.getRejectedExecutionHandler()
                : (RejectedExecutionHandler) REJECTION_HANDLER.of(pool);
    }

    /**
     * A private field of a class of the JDK's, which needs {@code java.util.concurrent} open to this library. The
     * agent opens it under collection weaving, the mode that weaves {@code execute} (#1269).
     */
    private static final class JdkField {
        private final String owner;
        private final String name;
        private final Class<?> type;

        /** The field, or {@code null} until it has been opened for reading. */
        private volatile @Nullable Field opened;

        JdkField(String owner, String name, Class<?> type) {
            this.owner = owner;
            this.name = name;
            this.type = type;
        }

        /** {@return what the field of {@code holder} holds, or {@code null} if it cannot be read} */
        @Nullable Object of(Object holder) {
            Field field = opened;
            try {
                if (field == null) {
                    field = Class.forName(owner).getDeclaredField(name);
                    if (!type.isAssignableFrom(field.getType()) || !field.trySetAccessible()) {
                        return null;
                    }
                    opened = field;
                }
                return field.getDeclaringClass().isInstance(holder) ? field.get(holder) : null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - a closed package or another JDK's layout leaves the executor unjudged
                return null;
            }
        }
    }

    /**
     * The methods by which a scheduler is given a task or makes a future of one. One of the program's own may look at the
     * task, and is taken to. {@code decorateTask} is another, which the agent can have handed the caller's task.
     */
    private static final Set<String> GIVEN_A_TASK = Set.of("execute", "submit", "schedule", "scheduleAtFixedRate",
            "scheduleWithFixedDelay", "invokeAll", "invokeAny", "newTaskFor");

    /** Names of the classes whose {@code decorateTask} the agent rewrote to be handed the caller's task (#2294). */
    static final Set<String> DECORATORS_WOVEN = ConcurrentHashMap.newKeySet();

    /** Per class of {@code ScheduledThreadPoolExecutor}: whether no method of the program's is handed a task's wrapper. */
    private static final ClassValue<Boolean> SCHEDULES_UNSEEN = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                for (Class<?> c = type; c != ScheduledThreadPoolExecutor.class; c = c.getSuperclass()) {
                    for (Method declared : c.getDeclaredMethods()) {
                        if (GIVEN_A_TASK.contains(declared.getName())
                                || ("decorateTask".equals(declared.getName()) && !DECORATORS_WOVEN.contains(c.getName()))) {
                            return false;
                        }
                    }
                }
                return true;
            } catch (RuntimeException | LinkageError unreadable) { // NOPMD - unreadable means "may look"
                return false;
            }
        }
    };

    /**
     * {@return whether {@code pool} runs a wrapper in place of a caller's task, and hands it to no code of the program's}
     * (#2148, #2294): a {@code ScheduledThreadPoolExecutor}, or the JDK's own {@code ForkJoinPool}, which is a scheduler
     * too since JDK 25. Either queues futures of its own. So {@code getQueue()}, {@code shutdownNow()},
     * {@code beforeExecute} and {@code afterExecute} have those and not the wrapper, and a {@code remove} of the caller's
     * task finds nothing with or without one. A subclass of the first may have a method that is given the task, and is then
     * left alone. So is every subclass of the second.
     */
    static boolean schedulesUnseen(@Nullable Executor pool) {
        return pool instanceof ScheduledThreadPoolExecutor ? SCHEDULES_UNSEEN.get(pool.getClass())
                : pool != null && pool.getClass() == ForkJoinPool.class;
    }

    /** {@return the executor {@code wrapper} forwards to, or {@code null} if it cannot be read} */
    static @Nullable Executor delegate(Executor wrapper) {
        return (Executor) DELEGATE.of(wrapper);
    }

    /** {@return whether {@code pool} leaves the getters of its two sizes to the JDK} */
    static boolean hasTheJdksSizes(ThreadPoolExecutor pool) {
        return GETTERS.get(pool.getClass()).sizes();
    }

    /** {@return the executor an {@code ExecutorCompletionService} submits to, or {@code null} if it cannot be read} */
    static @Nullable Object executorOf(Object service) {
        return COMPLETION_EXECUTOR.of(service);
    }

    /** {@return the queue an {@code ExecutorCompletionService} puts its ended tasks in, or {@code null} if it cannot be read} */
    static @Nullable Object completionQueueOf(Object service) {
        return COMPLETION_QUEUE.of(service);
    }

    private PoolParts() {
    }
}
