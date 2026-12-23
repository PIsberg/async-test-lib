package se.deversity.asynctest.diagnostics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

/**
 * Which moments of a run a {@code notify} or a {@code Condition.signal} under a lock puts in order,
 * for {@link LockOrderValidator} alone (#2278).
 *
 * <p>A thread that changes state under a lock and signals hands over to whoever holds that lock
 * later, whether that one waited or came late and found the state changed already. So a thread that
 * holds a lock after another signalled under it comes after what the signaller had done.
 *
 * <p>That is more than the program promises: a thread may take the lock later by luck, without
 * looking at what was signalled. {@link HappensBefore} must not hold such an edge, since it would
 * hide a race; here it can only hide a prompt about threads the body started, in a round where the
 * two happened to fall that way round. A state polled under a lock nobody signals under orders nothing.
 */
final class SignalHandOffs {

    /** The most hand-offs of one round. Past it nothing is known, and every two moments of the round count as ordered. */
    static final int MAX_PER_ROUND = 512;

    /** The most hand-offs kept for one run, past which a round counts as one over {@link #MAX_PER_ROUND}. */
    static final int MAX_PER_RUN = 16_384;

    /** What a thread had done when it signalled under a lock, and who has held the lock since. */
    private static final class Signal {
        final long signaller = Thread.currentThread().threadId();
        final HappensBefore.Stamp sent = HappensBefore.handOff();
        private final Set<Long> takers = new HashSet<>(4);


        /** {@return whether {@code thread} had not taken this signal before} */
        synchronized boolean takenBy(long thread) {
            return takers.add(thread);
        }
    }

    /** What thread {@code to} does past its {@code taken}th step comes after everything {@code sent} covers. */
    private record HandOff(HappensBefore.Stamp sent, long to, int taken) {
        boolean covers(long thread, HappensBefore.Stamp moment) {
            int own = moment.countOf(thread);
            return own > 0 && sent.countOf(thread) >= own;
        }

        boolean isBefore(HappensBefore.Stamp moment) {
            return moment.countOf(to) > taken;
        }
    }

    /** The hand-offs of one round, guarded by this object's monitor. */
    private static final class Round {
        final List<HandOff> handOffs = new ArrayList<>();
        boolean overflowed;
    }

    /**
     * The last signal under each lock, in the round in progress. The last is enough: its thread held the
     * lock, so it had taken the one before it.
     */
    private final Map<IdentityKey, Signal> signals = new ConcurrentHashMap<>();
    private final Map<Integer, Round> rounds = new ConcurrentHashMap<>();
    private final AtomicInteger kept = new AtomicInteger();

    /** Whether a signal was made in this round: what a run without any pays for is this read. */
    private volatile boolean any;
    /** Whether a thread the body started nested locks in this round, which is all a hand-off is kept for. */
    private volatile boolean nested;

    /** Starts a round: the last one's signals go, and its hand-offs too unless a nesting may need them. */
    void roundStarting(int ended) {
        signals.clear();
        any = false;
        if (!nested) {
            Round unused = rounds.remove(ended);
            if (unused != null) {
                synchronized (unused) {
                    kept.addAndGet(-unused.handOffs.size());
                }
            }
        }
        nested = false;
    }

    /** A thread the body started nested one lock in another. */
    void helperNested() {
        if (!nested) {
            nested = true;
        }
    }

    /** The calling thread, which holds {@code lock}, is about to signal under it. */
    void signalling(Object lock, int round) {
        holding(lock, round);
        signals.put(new IdentityKey(lock), new Signal());
        any = true;
    }

    /** {@return whether {@link #holding} has anything to look for} */
    boolean any() {
        return any;
    }

    /** The calling thread holds {@code lock}, so the last signal made under it came before. */
    void holding(Object lock, int round) {
        if (!any) {
            return;
        }
        Signal last = signals.get(new IdentityKey(lock));
        long me = Thread.currentThread().threadId();
        if (last != null && last.signaller != me && last.takenBy(me)) {
            int taken = HappensBefore.handOff().countOf(me);
            HappensBefore.current(); // what follows is one step further, a thread it starts next included
            keep(new HandOff(last.sent, me, taken), round);
        }
    }

    private void keep(HandOff handOff, int round) {
        Round into = rounds.computeIfAbsent(round, k -> new Round());
        synchronized (into) {
            if (into.overflowed) {
                return;
            }
            if (into.handOffs.size() >= MAX_PER_ROUND || kept.get() >= MAX_PER_RUN) {
                into.overflowed = true;
                kept.addAndGet(-into.handOffs.size());
                into.handOffs.clear();
                return;
            }
            into.handOffs.add(handOff);
            kept.incrementAndGet();
        }
    }

    /**
     * {@return whether hand-offs of {@code round}, with what {@link HappensBefore} knows between them, lead
     * from {@code earlier} to {@code later}}
     *
     * @param thread  the thread {@code earlier} was taken on
     * @param earlier the moment that would come first
     * @param later   the moment that would come after it
     */
    boolean ordered(long thread, HappensBefore.Stamp earlier, HappensBefore.Stamp later, int round) {
        Round made = rounds.get(round);
        if (made == null) {
            return false;
        }
        synchronized (made) {
            return made.overflowed || leads(made.handOffs, thread, earlier, later);
        }
    }

    private static boolean leads(List<HandOff> handOffs, long thread, HappensBefore.Stamp earlier,
                                 HappensBefore.Stamp later) {
        boolean[] reached = new boolean[handOffs.size()];
        Deque<HandOff> next = new ArrayDeque<>();
        for (int i = 0; i < reached.length; i++) {
            if (handOffs.get(i).covers(thread, earlier)) {
                reached[i] = true;
                next.add(handOffs.get(i));
            }
        }
        for (@Nullable HandOff from = next.poll(); from != null; from = next.poll()) {
            if (from.isBefore(later)) {
                return true;
            }
            for (int i = 0; i < reached.length; i++) {
                if (!reached[i] && from.isBefore(handOffs.get(i).sent)) {
                    reached[i] = true;
                    next.add(handOffs.get(i));
                }
            }
        }
        return false;
    }

    /** Forgets everything, for the validator's own reset. */
    void clear() {
        signals.clear();
        rounds.clear();
        kept.set(0);
        any = false;
        nested = false;
    }
}
