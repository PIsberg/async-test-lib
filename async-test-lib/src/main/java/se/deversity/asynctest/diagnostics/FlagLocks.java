package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The locks code builds from a plain {@code boolean} field (#2270), or a {@code Thread} one (#2273).
 *
 * <p>A hand-written pool finds an item with {@code !item.inUse} and sets {@code item.inUse = true} under
 * the pool's monitor; until {@code giveBack} clears it, that thread alone uses the item. No lock is held
 * meanwhile, so what the thread does with the item read as unguarded. The flag is the lock: one store takes
 * it, where the method has just found it free, and one gives it back. The agent's {@code FlagTakeAnalysis}
 * says which stores those are.
 *
 * <p>A flag guards only while everything seen of it agrees with that. It is given up for the rest of the
 * run, for that object, when it is
 * <ul>
 *   <li>taken while taken, unless the thread that has it stores itself as the owner again, or set to the taken value by a store that did not look: it keeps nobody out;</li>
 *   <li>cleared by a thread other than the one that took it: it is a signal, and what the first thread did
 *       after the clearing is ordered with nothing;</li>
 *   <li>stored under no lock that every store of it had in common.</li>
 * </ul>
 * And a field no holder ever gave back in {@link #SET_ONCE_AFTER} takes, on any object, marks something
 * started or done, and counts no more. Each of these loses a guard, which can report an access and never
 * hide one.
 *
 * <p>Not followed: a flag looked at in one method and set in another, or set after a call to other code, one
 * an item's constructor sets, an {@code int} or another reference used as one, and a volatile flag, whose stores and
 * loads order the threads already.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class FlagLocks {

    /** How many takes of a field with none given back by its holder make it no lock. */
    static final int SET_ONCE_AFTER = 32;

    /** The flags of each object, by their field. */
    private static final WeakInstances<Map<String, Flag>> FLAGS = new WeakInstances<>();
    /** How each field is used, by its name; a field is here once a store has taken it. */
    private static final Map<String, Use> USES = new ConcurrentHashMap<>();

    private FlagLocks() { }

    /**
     * Records that the calling thread is about to store {@code value} in a plain {@code boolean} field.
     *
     * @param owner   the object the field belongs to
     * @param value   what it stores
     * @param field   the field, as {@code declaringClass.field}
     * @param takes   whether the storing method had just found the other value there, or made the object
     */
    public static void storing(@Nullable Object owner, boolean value, String field, boolean takes) {
        storing(owner, value, field, takes, false);
    }

    /**
     * {@link #storing} for a plain {@code Thread} field (#2273): the current thread takes it by storing itself,
     * and gives it back by storing {@code null}. One that has it may store itself again, as a lock that can be
     * entered twice does. A thread that stores another one takes nothing, and the field is no lock then.
     *
     * @param owner  the object the field belongs to
     * @param holder the thread it stores, or {@code null}
     * @param field  the field, as {@code declaringClass.field}
     * @param takes  whether the storing method had just found {@code null} or the current thread there
     */
    @SuppressWarnings("ReferenceEquality") // the same thread
    public static void owning(@Nullable Object owner, @Nullable Thread holder, String field, boolean takes) {
        boolean mine = holder == Thread.currentThread(); // NOPMD CompareObjectsWithEquals - the same thread
        storing(owner, holder != null, field, takes && mine, mine);
    }

    private static void storing(@Nullable Object owner, boolean value, String field, boolean takes, boolean mine) {
        Use use = USES.get(field);
        if (owner == null || (use == null && !takes)) {
            return;
        }
        Map<String, Flag> flags = FLAGS.get(owner);
        Flag flag = flags == null ? null : flags.get(field);
        if (flag == null) {
            if (!takes || (use != null && use.isSetOnce())) {
                return;
            }
            Use used = USES.computeIfAbsent(field, name -> new Use());
            flag = FLAGS.computeIfAbsent(owner, () -> new ConcurrentHashMap<>(2))
                    .computeIfAbsent(field, name -> new Flag(owner, name, value, used));
        }
        flag.storing(owner, value, takes, mine);
    }

    /** Forgets every flag, at the start of a run. */
    public static void clear() {
        for (Map<String, Flag> flags : FLAGS.values()) {
            for (Flag flag : flags.values()) {
                flag.noLock = true; // a thread of no run may hold it still, and would for ever
            }
        }
        FLAGS.clear();
        USES.clear();
    }

    /** What is known of a field on every object that has it. */
    private static final class Use {
        private final AtomicInteger takes = new AtomicInteger();
        private volatile boolean givenBack;

        boolean isSetOnce() {
            return !givenBack && takes.get() >= SET_ONCE_AFTER;
        }
    }

    /** One flag of one object. */
    private static final class Flag implements HeldLocks.UnseenLock {
        private static final long NOBODY = 0L;

        private final WeakReference<Object> owner;
        private final int identity;
        /** The value that takes it: what the first store that looked at it stored. */
        private final boolean taken;
        private final Use use;
        private volatile long holder = NOBODY;
        private volatile boolean noLock;
        /** The locks common to every store so far, {@code null} before the first. */
        private int @Nullable [] locks;

        Flag(Object owner, String field, boolean taken, Use use) {
            this.owner = new WeakReference<>(owner);
            // Negative, so that it is no object's identity hash and hence no monitor's.
            this.identity = (31 * System.identityHashCode(owner) + field.hashCode()) | Integer.MIN_VALUE;
            this.taken = taken;
            this.use = use;
        }

        synchronized void storing(Object instance, boolean value, boolean takes, boolean mine) {
            if (noLock) {
                return;
            }
            long me = Thread.currentThread().threadId();
            locks = HeldLocks.intersect(locks, instance);
            if (locks.length == 0) {
                noLock = true;
            } else if (value == taken) {
                if (mine && holder == me) {
                    return; // it has the object, and says so again
                }
                if (holder == NOBODY && takes) {
                    use.takes.incrementAndGet();
                    holder = me;
                    HeldLocks.mayHoldUnseen(this);
                } else {
                    noLock = true;
                }
            } else if (holder == me) {
                use.givenBack = true;
                holder = NOBODY;
                HeldLocks.unseenReleased(this);
            } else if (holder != NOBODY) {
                noLock = true;
            }
        }

        @Override
        public int identity() {
            return identity;
        }

        @Override
        public boolean heldNow() {
            return holder == Thread.currentThread().threadId() && !noLock && !use.isSetOnce() && owner.get() != null;
        }
    }
}
