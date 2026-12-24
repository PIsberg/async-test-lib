package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
import se.deversity.asynctest.diagnostics.DeadlineOutlivedMutationDetector;

/**
 * The agent feed of {@code DEADLINE_OUTLIVED_MUTATION} (#2186): the deadline a woven
 * {@code orTimeout}, {@code completeOnTimeout} or timed {@code get} puts on a task a woven
 * {@code supplyAsync} or {@code runAsync} handed over, and the woven writes that task makes to
 * state it was handed.
 *
 * <p>Which writes count is the design question #2169 left open: a task that builds its result in
 * objects of its own after the deadline harms nobody. A write counts only when its target is shared
 * by construction: a static field, or an object the task's function captured or reaches from
 * there within three references, or one a static field of the function's declaring class refers
 * to, all read once when the deadline is set. An object the task allocates cannot be among them,
 * so its scratch is never judged; state reached further away is missed, which errs toward silence.
 *
 * @since 1.16.0
 */
@API(status = Status.INTERNAL, since = "1.16.0")
public final class AgentDeadlineHooks {

    /**
     * Set once a deadline has been put on a handed task, so every woven write before then costs one
     * volatile read and nothing else.
     */
    private static volatile boolean seen;

    private AgentDeadlineHooks() {
    }

    /** One task's deadline: the detector, the future that bounds it, and the state it was handed. */
    static final class Deadline {
        final DeadlineOutlivedMutationDetector detector;
        final @Nullable WeakReference<CompletableFuture<?>> bounded;
        final boolean substitutes;
        final Set<Object> handed;

        Deadline(DeadlineOutlivedMutationDetector detector, @Nullable CompletableFuture<?> bounded,
                 boolean substitutes, Set<Object> handed) {
            this.detector = detector;
            this.bounded = bounded == null ? null : new WeakReference<>(bounded);
            this.substitutes = substitutes;
            this.handed = handed;
        }
    }

    /**
     * A woven {@code orTimeout} or {@code completeOnTimeout} returned {@code bounded}: when a woven
     * submission on this thread made it, its task now has a deadline. A {@code completeOnTimeout}
     * substitutes a value, which cannot be told from the task's own, so its deadline counts as passed
     * when the future is done while the task still runs.
     */
    static void bound(CompletableFuture<?> bounded, boolean substitutes) {
        DeadlineOutlivedMutationDetector detector = AsyncTestContext.currentDeadlineOutlivedMutationDetector();
        if (detector == null) {
            return;
        }
        HandedTask task = taskBehind(bounded);
        if (task == null) {
            return;
        }
        deadlineOf(task, detector, bounded, substitutes);
        if (!substitutes) {
            detector.watch(bounded, task);
        }
    }

    /** A woven timed {@code get} of {@code future} timed out: the caller stopped waiting for its task. */
    static void missed(Future<?> future) {
        DeadlineOutlivedMutationDetector detector = AsyncTestContext.currentDeadlineOutlivedMutationDetector();
        if (detector == null) {
            return;
        }
        HandedTask task = taskBehind(future);
        if (task == null) {
            return;
        }
        deadlineOf(task, detector, null, false);
        detector.recordDeadlineExpired(task);
    }

    /**
     * Called by the woven field and collection writes: a write of {@code target} on the calling
     * thread is reported when the thread runs a task whose deadline has passed and the receiver is
     * state that task was handed. One volatile read until any deadline was set.
     *
     * @param receiver    the object written, the declaring class for a static field, or {@code null}
     * @param staticField whether the write is to a static field
     * @param target      what was written, for the report
     */
    public static void written(@Nullable Object receiver, boolean staticField, String target) {
        if (!seen) {
            return;
        }
        HandedTask task = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Deadline deadline = task == null ? null : task.deadline;
        if (deadline == null || (!staticField && (receiver == null || !deadline.handed.contains(receiver)))) {
            return;
        }
        if (deadline.substitutes) {
            CompletableFuture<?> bounded = deadline.bounded == null ? null : deadline.bounded.get();
            if (bounded == null || !bounded.isDone()) {
                return;
            }
            // Done while its own task still runs: only the timeout, or a caller giving up, did that.
            deadline.detector.recordDeadlineExpired(task);
        }
        deadline.detector.recordMutation(task, target);
    }

    private static @Nullable HandedTask taskBehind(Object future) {
        return AgentHandOffHooks.Submissions.peek(future) instanceof HandedTask task ? task : null;
    }

    private static void deadlineOf(HandedTask task, DeadlineOutlivedMutationDetector detector,
                                   @Nullable CompletableFuture<?> bounded, boolean substitutes) {
        Object function = task.task();
        if (task.deadline == null && function != null) { // else it has ended, and changes nothing any more
            task.deadline = new Deadline(detector, bounded, substitutes, handedTo(function));
        }
        seen = true;
    }

    /** How many references from the function a handed object may lie. */
    private static final int DEPTH = 3;

    /** The most objects one deadline keeps, so a function capturing a large graph costs a bounded walk. */
    private static final int MAX_HANDED = 512;

    /**
     * {@return what {@code function} was handed}: the objects it captured and what they refer to, up
     * to {@link #DEPTH} references away, and what the static fields of its declaring class refer to,
     * by identity and at most {@link #MAX_HANDED} of them. The JDK's own objects are included but not
     * looked into, so a captured map counts and its entries do not.
     */
    static Set<Object> handedTo(Object function) {
        Set<Object> handed = Collections.newSetFromMap(new IdentityHashMap<>());
        handed.addAll(referents(function.getClass().getNestHost(), true));
        Set<Object> level = referents(function, false);
        for (int depth = 1; depth <= DEPTH && !level.isEmpty() && handed.size() < MAX_HANDED; depth++) {
            Set<Object> next = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Object reached : level) {
                if (handed.size() >= MAX_HANDED) {
                    break;
                }
                if (handed.add(reached) && depth < DEPTH && !jdk(reached.getClass())) {
                    next.addAll(referents(reached, false));
                }
            }
            level = next;
        }
        return handed;
    }

    /** {@return the non-null references in {@code owner}'s fields, static ones when {@code owner} is a class} */
    private static Set<Object> referents(Object owner, boolean statics) {
        Set<Object> found = Collections.newSetFromMap(new IdentityHashMap<>());
        Class<?> type = statics ? (Class<?>) owner : owner.getClass();
        for (Class<?> c = type; c != null && c != Object.class && !jdk(c); c = statics ? null : c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) != statics || field.getType().isPrimitive()
                        || !field.trySetAccessible()) {
                    continue;
                }
                try {
                    Object value = field.get(statics ? null : owner);
                    if (value != null) {
                        found.add(value);
                    }
                } catch (IllegalAccessException | RuntimeException unreadable) { // NOPMD - an unreadable field hands nothing
                    // A field this module may not read: what it holds is not counted as handed.
                }
            }
        }
        return found;
    }

    private static boolean jdk(Class<?> type) {
        String name = type.getName();
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }
}
