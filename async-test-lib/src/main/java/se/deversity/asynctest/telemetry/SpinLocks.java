package se.deversity.asynctest.telemetry;

import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.LockWords;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The compare-and-swap spinlocks the woven hooks in {@link TelemetryRegistry} declare (#554, #558).
 *
 * <p>A spinlock is a flag some thread swaps from unlocked to locked, and what it writes before
 * swapping back is as guarded as anything written under a monitor. The flag is either an
 * {@code int} field of a receiver, reached through a {@code VarHandle} or an
 * {@code AtomicIntegerFieldUpdater}, or an {@code AtomicBoolean} or {@code AtomicInteger} that is
 * the lock itself. Each receiver-and-field, or each atomic object, gets one {@link Lock}, so every
 * thread that takes the spinlock declares the same lock and the lockset can intersect on it.
 *
 * <h2>Why a hold is re-confirmed rather than trusted</h2>
 *
 * <p>The weaver sees the acquire and the releases through the call forms listed below, but not
 * every release: an {@code Unsafe} store, a reflective write, or a release in code it does not
 * weave (the full list is below). A lock that stayed declared after such a release would make every later
 * access on that thread look guarded, and if every thread did the same, a real race would read as
 * consistently locked. That is the one direction this library must never take. So each
 * {@link Lock} is {@link HeldLocks.Revocable}: whenever the thread's lockset is read, the lock is
 * kept only while its flag still reads locked <em>and</em> this thread is the one that last won
 * it. An unobserved release by the holder turns the flag back; an unobserved release followed by
 * another thread's observed acquire changes the holder. Either drops the stale entry before the
 * next access is recorded.
 *
 * <h2>Revoking a stale holder before the next swap (#621)</h2>
 *
 * <p>Between another thread's won swap and that winner recording itself, the flag reads locked
 * again and the holder still names the thread that released unobserved, so that thread's accesses
 * would pass re-confirmation and share one lock with the winner's. A thread about to swap the
 * flag from unlocked therefore first revokes a stale holder: it reads the holder's {@link Stamp},
 * <em>then</em> the flag, and only if the flag reads unlocked does it compare-and-set that stamp
 * away. A stamp is a fresh object, written by a winner after its swap has landed, which is what
 * keeps this from ever revoking a live hold:
 * <ul>
 *   <li>a stamp read before a flag that reads unlocked belongs to a hold that had already ended;</li>
 *   <li>if a winner's swap lands after that read and it writes its stamp, the revoking
 *       compare-and-set finds a different object and fails, and no stamp is ever reused, so an
 *       ABA cannot make it succeed;</li>
 *   <li>if the revoking compare-and-set lands between a winner's swap and its stamp write, it
 *       clears a stamp the winner does not own, and the winner's write then replaces it.</li>
 * </ul>
 * Checking the flag before reading the stamp, or clearing on the flag alone as #648 did, loses
 * the first property: the swap and stamp write can both land between the check and the clear, and
 * a lock the winner genuinely holds is revoked, which reports correct code.
 *
 * <h2>A release between a contender's check and its swap (#658)</h2>
 *
 * <p>The stamp cannot close one window, and only observing the release does. If the holder's
 * release lands after the next winner has read the flag locked but before that winner's swap, no
 * revocation happens, and from the swap until the winner writes its stamp (a few instructions
 * inside {@code declare}) the old holder would still pass re-confirmation, so an access it records
 * there would look guarded by the winner's lock. An observed release closes that: it clears the
 * releasing thread's stamp and pops the lock from its lockset, and it runs on the releasing thread,
 * so that thread records nothing between its release and the bookkeeping, whichever side of it the
 * winner's swap and stamp write fall. The weaver therefore substitutes the value-returning releases
 * too, not only {@code set} and the swap back: a plain write of the flag field; on a
 * {@code VarHandle} {@code set}, {@code setVolatile}, {@code setRelease}, {@code setOpaque},
 * {@code compareAndSet}, every weak swap, and {@code getAndSet}, {@code getAndAdd},
 * {@code compareAndExchange} and the {@code getAndBitwiseOr}/{@code And}/{@code Xor} forms, each
 * with its {@code Acquire} and {@code Release} variant (#658, #667); on an updater
 * {@code compareAndSet}, {@code set}, {@code lazySet}, {@code getAndSet}, {@code getAndAdd},
 * {@code addAndGet}, {@code getAndDecrement}, {@code decrementAndGet}, {@code weakCompareAndSet},
 * {@code getAndUpdate}, {@code updateAndGet}, {@code getAndAccumulate} and
 * {@code accumulateAndGet}; on an {@code AtomicInteger} the same forms without the receiver, plus
 * {@code setPlain}, {@code setOpaque}, {@code setRelease}, {@code compareAndExchange} and its
 * {@code Acquire}/{@code Release} variants, and every weak swap including the deprecated
 * {@code weakCompareAndSet}; on an {@code AtomicBoolean} {@code compareAndSet}, {@code getAndSet},
 * {@code set}, {@code lazySet}, {@code setPlain}, {@code setOpaque}, {@code setRelease},
 * {@code compareAndExchange} and its variants, and every weak swap. For {@code getAndUpdate} and
 * {@code getAndAccumulate} the new value is not on the stack, so the hook reads the flag once the
 * call returns; another thread's acquire landing first reads as locked and leaves the hold to
 * re-confirmation.
 *
 * <p>The window stays open for a release through anything else, which is not observed:
 * <ul>
 *   <li>on a {@code VarHandle}: any call site whose declared result is neither {@code int} nor
 *       void (an {@code Object} or {@code long} result);</li>
 *   <li>a release through a subclass-typed call site, {@code Unsafe}, JNI, reflection, or in code
 *       the agent does not weave (the JDK, excluded packages, classes it could not retransform).
 *       These stay out of reach by design: there is no call site in woven code to substitute.</li>
 * </ul>
 * Both halves still have to fall in windows a few instructions wide on two threads at once, and
 * each ends the moment the winner declares, but for those forms it is a real false negative.
 *
 * <h2>What identifies a lock</h2>
 *
 * <p>The receiver's identity hash and the field, with a weak reference to the receiver so nothing is
 * retained and a collision can be told apart: two live objects that share a hash do not share a
 * lock, and the second one's acquire is simply not declared. That loses a guard, which can only
 * report an access, never hide one.
 */
final class SpinLocks {

    /** The pseudo-field an {@code AtomicBoolean} or {@code AtomicInteger} lock is keyed under. */
    private static final String ATOMIC = "#atomic";

    /**
     * Which field each {@code VarHandle} or {@code AtomicIntegerFieldUpdater} reaches, as
     * {@code declaringClass.field}; the empty string for a handle that was asked and cannot say.
     */
    private static final Map<Object, String> HANDLE_FIELDS = new ConcurrentHashMap<>();

    /**
     * Fields some thread has used as a spinlock flag.
     *
     * <p>Keeps the release check off the access path until a spinlock actually exists: the woven
     * write hook asks this set only when it is non-empty.
     */
    private static final Set<String> SPIN_FIELDS = ConcurrentHashMap.newKeySet();

    /** One lock per flag, so every thread declares the same one. */
    private static final Map<Key, Lock> LOCKS = new ConcurrentHashMap<>();

    /**
     * How many won swaps of a flag field, with no observed release of that field anywhere, make it
     * a one-shot state flag rather than a spinlock (#2056).
     */
    static final int ONE_SHOT_AFTER = 32;

    /**
     * How many {@code AtomicBoolean} or {@code AtomicInteger} locks one thread is taken to hold at
     * once before the oldest is judged a one-shot flag (#2063); see {@link AtomicHolds}.
     */
    static final int MAX_ATOMIC_HOLDS = 16;

    /** Each thread's atomic-object holds, oldest first; see {@link AtomicHolds}. */
    private static final ThreadLocal<AtomicHolds> ATOMIC_HOLDS = ThreadLocal.withInitial(AtomicHolds::new);

    /** What has been seen of each flag field's swaps and releases; see {@link FlagUse}. */
    private static final Map<String, FlagUse> FLAG_USES = new ConcurrentHashMap<>();

    /**
     * Whether a flag field behaves as a spinlock (#2056). A swap from 0 to 1 is also how a library
     * marks an object subscribed, initialised or completed, once, and never sets the flag back:
     * Armeria does it for every request. Declared as a lock, each such flag stays held by the
     * thread that set it for as long as the object lives, since it still reads 1 and that thread
     * won it. An event loop then carried 41 of them, every load it made under them looked
     * guarded, each was asked for its fields on every load, and past 64 a real lock it took was
     * not recorded at all. A field whose release has been observed even once is a spinlock for
     * good; one swapped {@link #ONE_SHOT_AFTER} times with none is not, and its holds are dropped
     * at the next re-confirmation. Dropping a hold can only report an access, never hide one.
     * The atomic-object pseudo-field is not judged here: it pools every {@code AtomicBoolean} and
     * {@code AtomicInteger}, spinlocks and one-shot flags alike, so {@link AtomicHolds} bounds
     * those per thread instead (#2063).
     */
    static final class FlagUse {

        private final AtomicInteger unreleasedSwaps = new AtomicInteger();

        private volatile boolean released;

        boolean isOneShot() {
            return !released && unreleasedSwaps.get() >= ONE_SHOT_AFTER;
        }

        void won() {
            if (!released && unreleasedSwaps.get() < ONE_SHOT_AFTER) {
                unreleasedSwaps.incrementAndGet();
            }
        }

        void released() {
            released = true;
        }
    }

    /**
     * The atomic-object locks one thread still holds, oldest first, bounded at
     * {@link #MAX_ATOMIC_HOLDS} (#2063).
     *
     * <p>Every {@code AtomicBoolean} and {@code AtomicInteger} is keyed under one pseudo-field, so
     * {@link FlagUse} cannot tell a {@code closed.compareAndSet(false, true)} that is never set back
     * from a spinlock. Each such flag stayed held by the thread that won it, and a thread winning
     * many of them, an event loop or a pool thread, filled its lockset until a real lock it took
     * past {@code HeldLocks}' 64 entries was not recorded. No real code holds sixteen spinlocks at
     * once, so a thread's oldest hold beyond that is revoked: it leaves the set at the next
     * re-confirmation, without the publication a release would make. A spinlock judged wrong
     * loses its guard, which can only report an access, never hide one; a later release of it is
     * harmless, and its next acquire declares it again.
     */
    private static final class AtomicHolds {

        private final Lock[] locks = new Lock[MAX_ATOMIC_HOLDS];
        private final Stamp[] stamps = new Stamp[MAX_ATOMIC_HOLDS];
        private int size;

        void won(Lock lock, Stamp stamp) {
            int kept = 0;
            for (int i = 0; i < size; i++) {
                if (locks[i].holdsWith(stamps[i])) {
                    locks[kept] = locks[i];
                    stamps[kept] = stamps[i];
                    kept++;
                }
            }
            if (kept == MAX_ATOMIC_HOLDS) {
                locks[0].revoke(stamps[0]);
                System.arraycopy(locks, 1, locks, 0, kept - 1);
                System.arraycopy(stamps, 1, stamps, 0, kept - 1);
                kept--;
            }
            for (int i = kept; i < size; i++) {
                locks[i] = null;
                stamps[i] = null;
            }
            locks[kept] = lock;
            stamps[kept] = stamp;
            size = kept + 1;
        }
    }

    /** {@return the use record of {@code field}, {@code null} for the atomic-object pseudo-field} */
    private static @Nullable FlagUse flagUse(String field) {
        if (ATOMIC.equals(field)) {
            return null;
        }
        FlagUse use = FLAG_USES.get(field);
        return use != null ? use : FLAG_USES.computeIfAbsent(field, f -> new FlagUse());
    }

    /**
     * The map size that triggers the next sweep of collected subjects.
     *
     * <p>An {@code AtomicInteger} counter that passes from 0 to 1 takes a lock entry like a real
     * spinlock does, so a suite that creates many short-lived counters would otherwise keep one
     * dead entry per counter for the life of the JVM. Doubling the threshold after each sweep keeps
     * the sweeps amortised over the entries that caused them.
     */
    private static final AtomicInteger NEXT_SWEEP = new AtomicInteger(4096);

    /** A flag: the identity hash of its receiver or atomic object, and its field. */
    private record Key(int subject, String field) { }

    /**
     * One observed won acquire, compared by identity (#621), so deliberately a class and not a record.
     *
     * <p>Never reused: a revoking compare-and-set holds the stamp it read, and the same object
     * written again by a later hold would let that stale read revoke the live one.
     */
    static final class Stamp {
        final long threadId;

        Stamp(long threadId) {
            this.threadId = threadId;
        }
    }

    private SpinLocks() {
    }

    /** Records that {@code handle}, a {@code VarHandle} or updater, reaches {@code field}. */
    static void bound(@Nullable Object handle, @Nullable String field) {
        if (handle != null && field != null) {
            HANDLE_FIELDS.put(handle, field);
        }
    }

    /** {@return whether a write to {@code field} could be the release of a spinlock} */
    static boolean isSpinField(String field) {
        return !SPIN_FIELDS.isEmpty() && SPIN_FIELDS.contains(field);
    }

    /** {@return whether any field has been used as a spinlock flag yet} */
    static boolean anySpinField() {
        return !SPIN_FIELDS.isEmpty();
    }

    /**
     * {@return the field {@code handle} reaches, resolving a handle bound before the agent attached,
     * or {@code null} when it cannot be told}
     *
     * <p>A handle whose class initialised before the attach never ran the woven binding call, so
     * the registry has no name for it. A direct instance-field handle can describe itself: its
     * nominal descriptor names the field and the class it was looked up in, which is unambiguous,
     * unlike guessing from the class's {@code int} fields. Anything else - an adapted handle, a
     * static field, an array element, a hidden class - describes itself as nothing and stays
     * unresolved, and a spinlock through it is not declared.
     */
    static @Nullable String fieldOf(VarHandle handle) {
        String field = HANDLE_FIELDS.get(handle);
        if (field == null) {
            field = ReferenceSlots.describe(handle);
            HANDLE_FIELDS.put(handle, field);
        }
        return field.isEmpty() ? null : field;
    }

    /**
     * {@return the field an updater reaches, or {@code null} when it cannot be told}
     *
     * <p>An updater whose binding call ran woven was named by it. One bound before the agent
     * attached never ran that call, and is resolved from the updater itself (#659): its target
     * class and field offset, read from the JDK's implementation, matched against an updater this
     * method makes for each {@code volatile int} field of that class. That names the field the swap
     * really touches, wherever the updater was made, so nothing is assumed about which classes the
     * weaver scanned or what a JDK superclass binds. #619 inferred the field from the receiver's
     * hierarchy instead, and an updater made in an unscanned class, or in a JDK superclass, could
     * leave exactly one recorded field that was the wrong one, which puts a lock on a flag nobody
     * took. Resolving here, at the woven call site, also works in whichever copy of the library the
     * woven class's own loader reaches, which weave-time records did not.
     *
     * <p>Reading the implementation needs {@code java.util.concurrent.atomic} open to this class's
     * module. The agent opens it, for each loader whose classes it weaves, to the module of the
     * copy of this class that loader resolves, and to nothing else (#668). Where that has not
     * happened (no agent, a woven loader that cannot resolve the library, or a JDK whose
     * implementation no longer has the {@code offset} and {@code tclass} fields and three-argument
     * constructor this reads, which {@code JdkUpdaterShapeCanaryTest} fails the build on), the
     * updater stays unresolved and a spinlock through it is not declared, which reports rather
     * than hides.
     */
    static @Nullable String fieldOf(AtomicIntegerFieldUpdater<?> updater) {
        String field = HANDLE_FIELDS.get(updater);
        if (field == null) {
            field = describe(updater, UPDATER_IMPL, int.class);
            HANDLE_FIELDS.put(updater, field);
            if (!field.isEmpty()) {
                SPIN_FIELDS.add(field);
            }
        }
        return field.isEmpty() ? null : field;
    }

    /**
     * {@return the field {@code updater} reaches, as {@code declaringClass.field}, or {@code null}}
     *
     * <p>{@link #fieldOf(AtomicIntegerFieldUpdater)} for an {@code AtomicLongFieldUpdater}, read the
     * same way from the JDK's implementation (#1275, #1317). A long field is never a spinlock flag,
     * so it is not added to the flags a release is checked against.
     */
    static @Nullable String longFieldOf(AtomicLongFieldUpdater<?> updater) {
        String field = HANDLE_FIELDS.get(updater);
        if (field == null) {
            field = describe(updater, LONG_UPDATER_IMPL, long.class);
            HANDLE_FIELDS.put(updater, field);
        }
        return field.isEmpty() ? null : field;
    }

    /**
     * The JDK's {@code AtomicLongFieldUpdater} implementation, read as {@link #UPDATER_IMPL} is.
     * {@code JdkUpdaterShapeCanaryTest} fails the build on a JDK where it changes shape.
     */
    static final String LONG_UPDATER_IMPL = "java.util.concurrent.atomic.AtomicLongFieldUpdater$CASUpdater";

    /**
     * The JDK's one {@code AtomicIntegerFieldUpdater} implementation, the only shape read.
     * {@code JdkUpdaterShapeCanaryTest} fails the build on a JDK where it, or the two fields and
     * the constructor {@code describe} reads, change shape.
     */
    static final String UPDATER_IMPL =
            "java.util.concurrent.atomic.AtomicIntegerFieldUpdater$AtomicIntegerFieldUpdaterImpl";

    /** The implementation's {@code long} field holding the swapped field's offset. */
    static final String UPDATER_OFFSET = "offset";

    /** The implementation's {@code Class} field holding the class that declares the swapped field. */
    static final String UPDATER_TARGET = "tclass";

    /**
     * {@return {@code targetClass.field} for the field {@code updater} really swaps, else ""}
     *
     * <p>"" whenever the answer is not certain: the implementation is not the JDK's ({@code implName}),
     * it cannot be read, or zero or several volatile {@code fieldType} fields of the target class
     * share the updater's offset. The int and long updaters' implementations have the same members.
     */
    @SuppressWarnings("ReferenceEquality")
    private static String describe(Object updater, String implName, Class<?> fieldType) {
        try {
            Class<?> impl = updater.getClass();
            if (!implName.equals(impl.getName()) || impl.getClassLoader() != null) {
                return "";
            }
            Field offsetField = impl.getDeclaredField(UPDATER_OFFSET);
            Field targetField = impl.getDeclaredField(UPDATER_TARGET);
            Constructor<?> make = impl.getDeclaredConstructor(Class.class, String.class, Class.class);
            if (!offsetField.trySetAccessible() || !targetField.trySetAccessible()
                    || !make.trySetAccessible()) {
                return "";
            }
            long offset = offsetField.getLong(updater);
            Class<?> target = (Class<?>) targetField.get(updater);
            String found = null;
            for (Field candidate : target.getDeclaredFields()) {
                int modifiers = candidate.getModifiers();
                if (candidate.getType() != fieldType || !Modifier.isVolatile(modifiers)
                        || Modifier.isStatic(modifiers)) {
                    continue;
                }
                // Made as the target class itself, which the constructor's access check always allows.
                Object twin = make.newInstance(target, candidate.getName(), target);
                if (offsetField.getLong(twin) == offset) {
                    if (found != null) {
                        return "";
                    }
                    found = candidate.getName();
                }
            }
            return found == null ? "" : target.getName() + '.' + found;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - unresolved is the safe answer
            return "";
        }
    }

    /**
     * Test-only seam: runs on the winning thread once its swap has landed and before any of the
     * lock's bookkeeping, which is the window #621 is about.
     */
    private static volatile @Nullable Runnable testHookAfterSwap;

    static void setTestHookAfterSwap(@Nullable Runnable hook) {
        testHookAfterSwap = hook;
    }

    /**
     * Test-only seam: runs on a thread about to swap once it has read a stamp and seen the flag
     * unlocked, and before it revokes that stamp.
     */
    private static volatile @Nullable Runnable testHookBeforeRevoke;

    static void setTestHookBeforeRevoke(@Nullable Runnable hook) {
        testHookBeforeRevoke = hook;
    }

    /**
     * Test-only seam: runs on a thread about to swap once it has finished checking for a stale
     * holder, and before its swap lands, which is the window #658 is about.
     */
    private static volatile @Nullable Runnable testHookAfterCheck;

    static void setTestHookAfterCheck(@Nullable Runnable hook) {
        testHookAfterCheck = hook;
    }

    @SuppressWarnings("PMD.NullAssignment")
    static void resetForTesting() {
        LOCKS.clear();
        FLAG_USES.clear();
        ATOMIC_HOLDS.remove();
        SPIN_FIELDS.clear();
        HANDLE_FIELDS.clear();
        testHookAfterSwap = null;
        testHookBeforeRevoke = null;
        testHookAfterCheck = null;
    }

    static @Nullable Lock lockFor(Object subject, String field) {
        return LOCKS.get(new Key(System.identityHashCode(subject), field));
    }

    static @Nullable Lock lockFor(Object atomic) {
        return lockFor(atomic, ATOMIC);
    }

    /**
     * Prepares for a swap from 0 to 1 on {@code receiver}'s {@code field}, revoking a stale
     * holder before the swap instruction lands (#621).
     */
    static void aboutToAcquire(@Nullable Object receiver, @Nullable VarHandle handle) {
        if (receiver == null || handle == null || !anySpinField()) {
            return;
        }
        String field = fieldOf(handle);
        if (field != null && isSpinField(field)) {
            aboutToAcquire(receiver, field);
        }
    }

    /**
     * Prepares for a swap from 0 to 1 on {@code receiver}'s {@code field} through an updater (#621).
     */
    static void aboutToAcquire(@Nullable Object receiver,
                              @Nullable AtomicIntegerFieldUpdater<?> updater) {
        if (receiver == null || updater == null || !anySpinField()) {
            return;
        }
        String field = fieldOf(updater);
        if (field != null && isSpinField(field)) {
            aboutToAcquire(receiver, field);
        }
    }

    /**
     * Prepares for a swap from 0 to 1 on {@code atomic} (#621).
     */
    static void aboutToAcquire(@Nullable Object atomic) {
        if (atomic == null || LOCKS.isEmpty()) {
            return;
        }
        aboutToAcquire(atomic, ATOMIC);
    }

    private static void aboutToAcquire(Object subject, String field) {
        Lock lock = LOCKS.get(new Key(System.identityHashCode(subject), field));
        if (lock != null && lock.isFor(subject)) {
            lock.aboutToAcquire();
        }
    }

    /** Declares a won acquire of {@code receiver}'s flag {@code field}, confirmed through {@code handle}. */
    static void acquire(Object receiver, String field, VarHandle handle) {
        SPIN_FIELDS.add(field);
        declare(receiver, field, handle, null);
    }

    /** Declares a won acquire of {@code receiver}'s flag {@code field}, confirmed through {@code updater}. */
    static void acquire(Object receiver, String field, AtomicIntegerFieldUpdater<Object> updater) {
        SPIN_FIELDS.add(field);
        declare(receiver, field, null, updater);
    }

    /** Declares a won acquire of an {@code AtomicBoolean} or {@code AtomicInteger} used as the lock. */
    static void acquire(Object atomic) {
        declare(atomic, ATOMIC, null, null);
    }

    /** Releases {@code receiver}'s flag {@code field} if this thread declared it. */
    static void release(@Nullable Object receiver, String field) {
        if (receiver == null || LOCKS.isEmpty()) {
            return;
        }
        Lock lock = LOCKS.get(new Key(System.identityHashCode(receiver), field));
        if (lock != null && lock.isFor(receiver)) {
            lock.releasedBy(Thread.currentThread().threadId());
            FlagUse use = lock.use;
            if (use != null) {
                use.released();
            }
            HeldLocks.released(lock);
        }
    }

    /** Releases an atomic object used as the lock, if this thread declared it. */
    static void release(@Nullable Object atomic) {
        release(atomic, ATOMIC);
    }

    private static void declare(Object subject, String field, @Nullable VarHandle handle,
                                @Nullable AtomicIntegerFieldUpdater<Object> updater) {
        Runnable hook = testHookAfterSwap;
        if (hook != null) {
            hook.run();
        }
        FlagUse use = flagUse(field);
        if (use != null && use.isOneShot()) {
            return;
        }
        Key key = new Key(System.identityHashCode(subject), field);
        Lock lock = LOCKS.get(key);
        if (lock == null) {
            Lock fresh = new Lock(subject, field, handle, updater, use);
            Lock raced = LOCKS.putIfAbsent(key, fresh);
            lock = raced == null ? fresh : raced;
            if (raced == null) {
                sweepIfLarge();
            }
        } else if (lock.isGone()) {
            // The receiver this entry was for has been collected and its hash reused.
            Lock fresh = new Lock(subject, field, handle, updater, use);
            lock = LOCKS.replace(key, lock, fresh) ? fresh : LOCKS.get(key);
        }
        if (lock == null || !lock.isFor(subject)) {
            // Two live objects share an identity hash. Sharing one lock would let one guard the
            // other, so this acquire goes undeclared: its writes report rather than hide.
            return;
        }
        Stamp stamp = lock.wonBy(Thread.currentThread().threadId());
        if (use != null) {
            use.won();
        } else if (ATOMIC.equals(field)) {
            ATOMIC_HOLDS.get().won(lock, stamp);
        }
        if (!HeldLocks.holds(lock)) {
            HeldLocks.acquired(lock);
        }
    }

    /** Drops entries whose subject has been collected, once the map has grown past the threshold. */
    private static void sweepIfLarge() {
        int threshold = NEXT_SWEEP.get();
        if (LOCKS.size() < threshold || !NEXT_SWEEP.compareAndSet(threshold, Integer.MAX_VALUE)) {
            return;
        }
        LOCKS.values().removeIf(Lock::isGone);
        NEXT_SWEEP.set(Math.max(4096, LOCKS.size() * 2));
    }

    /**
     * One spinlock, confirmed against its flag whenever a holder's lockset is read.
     *
     * <p>Only the identity of this object enters a lockset. The fields are how it answers
     * {@link #stillHeld()}: the flag it swaps, reached the way the acquire reached it.
     */
    static final class Lock implements HeldLocks.Revocable {

        private final WeakReference<Object> subject;
        private final String field;
        private final @Nullable VarHandle handle;
        private final @Nullable AtomicIntegerFieldUpdater<Object> updater;

        /** What is known of the flag field's use, {@code null} for an atomic object; see {@link FlagUse}. */
        final @Nullable FlagUse use;

        /**
         * The last observed winner, or {@code null} after an observed release or a revocation.
         *
         * <p>A fresh {@link Stamp} per won acquire rather than a thread id, so a compare-and-set
         * against a stamp read earlier can only match that one hold (#621). The one object this
         * costs is allocated on an observed won acquire, never on a spin or an access.
         */
        private final AtomicReference<@Nullable Stamp> holder = new AtomicReference<>();

        Lock(Object subject, String field, @Nullable VarHandle handle,
             @Nullable AtomicIntegerFieldUpdater<Object> updater, @Nullable FlagUse use) {
            this.subject = new WeakReference<>(subject);
            this.field = ATOMIC.equals(field) ? TelemetryRegistry.SLOT_VALUE : field;
            this.handle = handle == null ? null : handle.withInvokeBehavior();
            this.updater = updater;
            this.use = use;
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"})
        boolean isFor(Object candidate) {
            return subject.get() == candidate;
        }

        boolean isGone() {
            return subject.get() == null;
        }

        /**
         * Revokes a holder whose hold has ended unobserved, before this thread's swap lands (#621).
         *
         * <p>The stamp is read before the flag, and that order is the whole argument (see the
         * class javadoc): a stamp read ahead of a flag that reads unlocked cannot belong to a live
         * hold, and a hold won after the read has a different stamp the compare-and-set cannot
         * match. A contender spinning on a held lock reads the flag locked and writes nothing.
         */
        void aboutToAcquire() {
            Stamp seen = holder.get();
            if (seen != null && now() == 0) { // at a 2 its holder holds it still, and somebody waits
                Runnable hook = testHookBeforeRevoke;
                if (hook != null) {
                    hook.run();
                }
                holder.compareAndSet(seen, null);
            }
            Runnable afterCheck = testHookAfterCheck;
            if (afterCheck != null) {
                afterCheck.run();
            }
        }

        Stamp wonBy(long threadId) {
            Stamp stamp = new Stamp(threadId);
            holder.set(stamp);
            return stamp;
        }

        /** {@return whether the hold {@code stamp} names is still the current one} */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"})
        boolean holdsWith(Stamp stamp) {
            return holder.get() == stamp;
        }

        /** Ends the hold {@code stamp} names, if it is still the current one (#2063). */
        void revoke(Stamp stamp) {
            holder.compareAndSet(stamp, null);
        }

        /**
         * Clears the holder, but only from the thread that holds it.
         *
         * <p>A compare-and-set, not a check followed by a write. A release through a swap lands the
         * flag before this runs, so the next winner can record itself in between; a plain
         * {@code if (holder == me) holder = 0} could then erase that winner and revoke a lock it
         * genuinely holds, which would report its guarded writes.
         */
        void releasedBy(long threadId) {
            Stamp current = holder.get();
            if (current != null && current.threadId == threadId) {
                holder.compareAndSet(current, null);
            }
        }

        /**
         * {@return whether the calling thread is still the holder and the flag still reads locked,
         * and its field is not a one-shot flag ({@link FlagUse})}
         *
         * <p>Once another thread has counted on from the holder's 1 it does not: a futex lock's 2 says that somebody waits,
         * a drain loop's that there is more to do. The lock leaves the holder's set then, and what the holder does from there on
         * is under no lock that the accesses of earlier holders share. So it comes after them as whoever reads their 0 does. The
         * same goes for a flag that is taken for no lock any more ({@link FlagUse}, {@link AtomicHolds}).
         *
         * <p>Allocation-free but for that: one atomic read, a weak-reference read and one read of the
         * flag through the same handle, updater or atomic the acquire used.
         */
        @Override
        public boolean stillHeld() {
            Stamp current = holder.get();
            FlagUse flag = use;
            int now = now();
            boolean isAnothers = current != null && current.threadId != Thread.currentThread().threadId();
            boolean isHeld = now == 1 && current != null && !isAnothers && (flag == null || !flag.isOneShot());
            if (!isHeld) {
                LockWords.lost(subject.get(), field, now != 0 && (now != 1 || !isAnothers));
            }
            return isHeld;
        }

        /** {@return the number the flag holds, 0 for one that is gone} */
        private int now() {
            Object target = subject.get();
            if (target == null) {
                return 0;
            }
            if (handle != null) {
                return (int) handle.getVolatile(target);
            }
            if (updater != null) {
                return updater.get(target);
            }
            if (target instanceof AtomicBoolean flag) {
                return flag.get() ? 1 : 0;
            }
            return target instanceof AtomicInteger count ? count.get() : 0;
        }
    }
}
