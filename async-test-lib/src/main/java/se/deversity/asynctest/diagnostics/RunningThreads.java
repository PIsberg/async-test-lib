package se.deversity.asynctest.diagnostics;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;

/**
 * The threads that have a clock, by id, so that a clock past the cap drops an ended thread's
 * entry before a running one's ({@link HappensBefore.Stamp#join}, #1172).
 */
final class RunningThreads {

    private static final Map<Long, ThreadRef> RUNNING = new ConcurrentHashMap<>();

    /** Where {@link #RUNNING}'s references arrive once their thread is collected. */
    private static final ReferenceQueue<Thread> ENDED = new ReferenceQueue<>();

    private RunningThreads() {
    }

    /** {@code thread} gets a clock. */
    static void add(Thread thread) {
        for (Reference<?> gone = ENDED.poll(); gone != null; gone = ENDED.poll()) {
            RUNNING.remove(((ThreadRef) gone).id, gone);
        }
        RUNNING.put(thread.threadId(), new ThreadRef(thread));
        RunStart.clockMade(thread.threadId());
    }

    /** Hands {@code each} the id of every thread that has a clock and is still running. */
    static void forEach(LongConsumer each) {
        for (ThreadRef ref : RUNNING.values()) {
            Thread thread = ref.get();
            if (thread != null && thread.isAlive()) {
                each.accept(ref.id);
            }
        }
    }

    /**
     * {@return whether the thread with id {@code thread} has a clock and is still running}; a
     * thread that never had one is not in any clock but a test's synthetic one.
     */
    static boolean has(long thread) {
        ThreadRef ref = RUNNING.get(thread);
        Thread running = ref == null ? null : ref.get();
        return running != null && running.isAlive();
    }

    /** A thread with a clock, by id, held weakly so that an ended thread can be collected. */
    private static final class ThreadRef extends WeakReference<Thread> {

        final long id;

        ThreadRef(Thread thread) {
            super(thread, ENDED);
            this.id = thread.threadId();
        }
    }
}
