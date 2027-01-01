package se.deversity.asynctest.telemetry;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import se.deversity.asynctest.diagnostics.WeakInstances;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The tasks that workers of a controlled run handed to an executor as they are, which it may look at: a
 * library's event loop, or a pool with methods of its own (#2313).
 *
 * <p>Nothing says where such a task starts, or that its thread works for the run, so the schedule could not
 * count it as work outside the round. It is known by its class: noted where it is handed over, and looked for
 * on the stack of a thread nobody knows that reaches a woven call while a round of the run is open. A task
 * handed over in code that is not woven is not noted, and nor is one of a class of the JDK, such as a
 * {@code FutureTask}, which says nothing about whose it is.
 *
 * <p>Internal: public because the agent's hooks are in another package.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class UnwrappedTasks {

    /** By run and not by round, since such a task may run in a later one. */
    private static final WeakInstances<Set<Class<?>>> BY_RUN = new WeakInstances<>();

    /** Tasks noted so far, in every run. */
    private static final AtomicLong NOTED = new AtomicLong();

    private static final ThreadLocal<Looks> LOOKS = ThreadLocal.withInitial(Looks::new);

    /** What the calling thread has reached since it last had a reason to look; numbers only, which a pool thread may keep. */
    private static final class Looks {
        private long news;
        private long points;
    }

    /** Sees the frame of a lambda's own class, which is hidden. */
    private static final StackWalker FRAMES = StackWalker.getInstance(
            Set.of(StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_HIDDEN_FRAMES));

    private UnwrappedTasks() {
    }

    /**
     * Notes {@code task} for the run whose controlled round the calling thread is a worker of, if any.
     *
     * @param task what the executor is about to be given
     * @param <T>  its type
     * @return {@code task}
     */
    public static <T> T handing(T task) {
        Object run = ControlledSchedule.runOfTheCallingWorker();
        if (run != null && task != null && task.getClass().getClassLoader() != null) {
            of(run).add(task.getClass());
            NOTED.incrementAndGet();
        }
        return task;
    }

    /** {@return the classes of the tasks noted for {@code run}, a live view} */
    static Set<Class<?>> of(Object run) {
        return BY_RUN.computeIfAbsent(run, ConcurrentHashMap::newKeySet);
    }

    /**
     * {@return whether the calling thread is to read its stack at this point}: at the first, second, fourth,
     * eighth and so on since a task was noted or a round was opened. Reading it takes tens of microseconds, and
     * a thread of the program that is at work in woven code all the while would pay that at each point. A task
     * that reaches fewer points than its thread had reached since the hand-over may go unseen.
     *
     * @param rounds how many controlled rounds were opened so far
     */
    static boolean looksNow(long rounds) {
        Looks looks = LOOKS.get();
        long news = NOTED.get() + rounds;
        if (looks.news != news) {
            looks.news = news;
            looks.points = 0;
        }
        looks.points++;
        return (looks.points & (looks.points - 1)) == 0;
    }

    /** {@return whether the calling thread is in the {@code run} or {@code call} of a task of one of {@code classes}} */
    static boolean runsOneOf(Set<Class<?>> classes) {
        return FRAMES.walk(frames -> frames.anyMatch(frame -> isRunOf(frame, classes)));
    }

    private static boolean isRunOf(StackWalker.StackFrame frame, Set<Class<?>> classes) {
        String method = frame.getMethodName();
        if (!"run".equals(method) && !"call".equals(method)) {
            return false;
        }
        Class<?> declaring = frame.getDeclaringClass();
        return declaring.getClassLoader() != null
                && classes.stream().anyMatch(declaring::isAssignableFrom); // a task may inherit its run()
    }
}
