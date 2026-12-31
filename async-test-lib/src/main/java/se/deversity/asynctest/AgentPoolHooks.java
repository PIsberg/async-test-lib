package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.Optional;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.PooledObjectUseAfterReturnDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * The agent feed of {@code POOLED_OBJECT_USE_AFTER_RETURN} (#2183): the telemetry registry hands
 * over every woven take and offer and every woven field access (without {@code fields=true}, every
 * woven getter and setter call, #2201, and the entry of the other methods, #2207), and the ones that
 * concern a pool
 * {@link HappensBefore#lendsAsAPool} confirms reach the detector.
 *
 * <p>The take is published after a woven {@code borrowObject} returns, so it is a borrow
 * ({@link PooledObjectUseAfterReturnDetector#recordPoolBorrowed}, where a take of a lease the thread
 * already holds is the pool's own nested call). The offer
 * is published before a woven {@code returnObject}, before the pool accepted anything, so it goes to
 * {@link PooledObjectUseAfterReturnDetector#recordPoolReturned}, which counts it only while the
 * object is lent. A field access is a use of its receiver
 * ({@link PooledObjectUseAfterReturnDetector#recordFieldUse}).
 *
 * <p>Until a confirmed pool has lent something in this JVM, a field access costs one volatile read
 * here, a take one class lookup, and an offer one, or two for a pool that extends one of the three
 * but is not confirmed, which also drops the thread's return marks; after that, a field access also costs a context
 * lookup and, for a receiver the detector does not track, one map lookup. A return to a confirmed
 * pool also walks the top of the stack to name its call site, and while a thread has a return in
 * progress, every access and offer on it walks down to that call site (#2141, {@link #accessStamped}).
 * An access a detector judges through {@code SelfGuard} (a collection, a {@code StringBuilder}) pays
 * one volatile read for that until an object went back to a confirmed pool in this JVM, and a thread
 * local lookup after it (#2208). The entry of a factory's woven {@code activateObject} or
 * {@code validateObject} pays the same volatile read, and a walk of a few frames after it
 * ({@link #callbackEntered}).
 *
 * @since 1.16.0
 */
@API(status = Status.INTERNAL, since = "1.16.0")
public final class AgentPoolHooks {

    /** Set once a confirmed pool lent an object on a run thread, which is when field uses can matter. */
    private static volatile boolean poolLent;

    /**
     * Per thread, the objects it gave back to a confirmed pool whose {@code returnObject} may still be
     * running (#2141), innermost last; empty otherwise. Made on the thread's first return and kept,
     * one small object per thread that ever returned to a pool, so a return allocates no holder.
     */
    private static final ThreadLocal<@Nullable Returns> RETURNING = new ThreadLocal<>();

    /** Set once an object went back to a confirmed pool, so an access pays one volatile read until then. */
    private static volatile boolean returnsSeen;

    /** The library's classes between a woven call site and the hooks here: their frames are skipped to find the call site. */
    private static final String TELEMETRY = "se.deversity.asynctest.telemetry.";
    private static final String REGISTRY = TELEMETRY + "TelemetryRegistry";
    private static final String FIELD_EVENTS = TELEMETRY + "FieldEvents";
    private static final String HAND_OFF_EVENTS = TELEMETRY + "HandOffEvents";

    /**
     * A thread's returns in progress, innermost last: each object, held weakly, and the frame that
     * made its woven {@code returnObject} call, named by its class, its method and the bytecode
     * index of that call, the instruction after the hook's. At most {@link #MAX} nested returns are
     * followed; a deeper nesting, or a second live return made from the same instruction (a
     * recursion through a callback), forgets them all, which only keeps findings.
     */
    private static final class Returns {
        static final int MAX = 4;
        final Object[] objects = new Object[MAX];
        final String[] classes = new String[MAX];
        final String[] methods = new String[MAX];
        final int[] calls = new int[MAX];
        int size;

        /**
         * Set when marks were dropped while their returns may still run (a clear, a walk cut short):
         * an unmarked outer return could then be matched by an inner one from the same method, so
         * every offer scans for one ({@link #callSite}) until a scan finds no pool return below.
         */
        boolean blind;

        void push(Object returned, StackWalker.StackFrame site) {
            String className = site.getClassName();
            String method = site.getMethodName();
            int call = site.getByteCodeIndex() + INVOKESTATIC_LENGTH;
            for (int i = 0; i < size; i++) {
                if (calls[i] == call && methods[i].equals(method) && classes[i].equals(className)) {
                    clear(); // two live returns from one instruction cannot be told apart
                    return;
                }
            }
            if (size == MAX) {
                clear();
                return;
            }
            objects[size] = new WeakReference<>(returned);
            classes[size] = className;
            methods[size] = method;
            // The pool's own call is the instruction right after the hook's INVOKESTATIC.
            calls[size] = call;
            size++;
        }

        void clear() {
            while (size > 0) {
                pop();
            }
            blind = true;
        }

        void pop() {
            size--;
            objects[size] = null;
            classes[size] = null;
            methods[size] = null;
        }

        boolean madeBy(StackWalker.StackFrame frame) {
            int top = size - 1;
            return methods[top].equals(frame.getMethodName()) && classes[top].equals(frame.getClassName());
        }
    }

    private AgentPoolHooks() {
    }

    /** Set once a woven {@code borrowObject} override ran, so a borrow pays one volatile read until then (#2209). */
    private static volatile boolean overrideSeen;

    /**
     * Per thread, the identity hash of the pool whose woven {@code borrowObject} override it entered
     * since its last woven borrow started, 0 for none, and the loans that pool had made by then (#2209,
     * #2217). One small array per thread that ever entered one. Two pools sharing a hash would only lose
     * one hand-off.
     */
    private static final ThreadLocal<long[]> OVERRIDDEN_BORROW = ThreadLocal.withInitial(() -> new long[2]);

    /** A woven borrow starts: an override entered before it is not this call's, or passes its own call on. */
    public static void borrowStarting() {
        if (overrideSeen) {
            OVERRIDDEN_BORROW.get()[0] = 0;
        }
    }

    /**
     * A woven override of a trusted pool's {@code borrowObject} was entered. Costs a read of the pool's count
     * of loans through a method handle.
     *
     * @param pool the pool it runs on
     */
    public static void borrowOverridden(Object pool) {
        overrideSeen = true;
        long[] entered = OVERRIDDEN_BORROW.get();
        entered[0] = System.identityHashCode(pool);
        entered[1] = HappensBefore.loansMade(pool);
    }

    /**
     * {@return whether the woven borrow that just returned {@code taken} on this thread ran a woven
     * override of {@code pool}'s {@code borrowObject} that lent by itself} An override that made a woven
     * borrow of its own answers no: that borrow started after the override was entered. So does one whose
     * pool made a loan meanwhile and has {@code taken} on loan, or cannot be asked: a helper the agent does
     * not weave may have made the borrow (#2217). Then the take is recorded, which can only withhold a
     * finding. Costs one volatile read until an override has run; after one that made no woven borrow, a
     * read of the pool's count of loans and, when that moved, a walk of the pool's table.
     *
     * @param taken what the borrow returned
     * @param pool  the pool the borrow was called on
     */
    public static boolean lentByAnOverride(@Nullable Object taken, @Nullable Object pool) {
        if (!overrideSeen || taken == null || pool == null) {
            return false;
        }
        long[] entered = OVERRIDDEN_BORROW.get();
        return entered[0] == System.identityHashCode(pool) && !HappensBefore.mayHaveLent(pool, taken, entered[1]);
    }

    /**
     * A woven take of {@code taken} out of {@code container}: a borrow, when a confirmed pool lent it.
     *
     * @param taken     the object lent; {@code null} records nothing
     * @param container what it was taken from; anything but a confirmed pool records nothing
     */
    public static void taken(@Nullable Object taken, @Nullable Object container) {
        if (taken == null || !HappensBefore.lendsAsAPool(container)) {
            return;
        }
        PooledObjectUseAfterReturnDetector detector = AsyncTestContext.currentPooledObjectUseAfterReturnDetector();
        if (detector == null) {
            return;
        }
        poolLent = true;
        detector.recordPoolBorrowed(container, taken);
    }

    /**
     * A woven offer of {@code offered} to {@code container}: a return, when a confirmed pool lent it.
     *
     * @param offered   the object given back; {@code null} records nothing
     * @param container what it was offered to; anything but a confirmed pool records nothing
     */
    public static void offered(@Nullable Object offered, @Nullable Object container) {
        Returns returns = returnsSeen ? RETURNING.get() : null;
        if (returns != null) {
            // A return that ended with no access after it is still marked: forget it before any
            // other offer, so a loop of returns from one call site keeps one mark, not one per
            // object, and a later return to a pool that is not confirmed cannot match it.
            forgetEnded(returns);
        }
        if (offered == null) {
            return;
        }
        if (!HappensBefore.lendsAsAPool(container)) {
            dropMarksFor(container); // ended returns were forgotten above
            return;
        }
        // The pool may still write it, in its passivateObject, before the next borrower can take it.
        if (returns == null) {
            returns = RETURNING.get();
            if (returns == null) {
                returns = new Returns();
                RETURNING.set(returns);
            }
        }
        StackWalker.StackFrame site = callSite(returns);
        if (site != null) {
            returns.push(offered, site);
        }
        returnsSeen = true;
        PooledObjectUseAfterReturnDetector detector = AsyncTestContext.currentPooledObjectUseAfterReturnDetector();
        if (detector != null) {
            detector.recordPoolReturned(container, offered);
        }
    }

    /**
     * A return to a pool that is not confirmed ({@link HappensBefore#lendsAsAPool}): it records
     * nothing, but when that pool extends a trusted one it runs the trusted {@code returnObject} and
     * factory callbacks, whose frames look like a marked return's. Every mark is then dropped and the
     * thread made {@link Returns#blind} (#2141 fifth review): a mark an earlier return from the same
     * instruction left, or one an outer return to a confirmed pool still holds (this return made from
     * its idle step), would match this pool's passivate step, and a confirmed return made inside this
     * one's passivate step would be matched by its frame. Any other pool only has its ended returns
     * forgotten.
     *
     * @param pool the object {@code returnObject} was called on
     */
    public static void offeredToUnconfirmedPool(@Nullable Object pool) {
        if (dropMarksFor(pool)) {
            return;
        }
        Returns returns = returnsSeen ? RETURNING.get() : null;
        if (returns != null) {
            forgetEnded(returns);
        }
    }

    /** {@return whether {@code pool} extends a trusted pool, after dropping every mark and making the thread blind} */
    private static boolean dropMarksFor(@Nullable Object pool) {
        if (pool == null || !EXTENDS_TRUSTED_POOL.get(pool.getClass())) {
            return false;
        }
        Returns returns = RETURNING.get();
        if (returns == null) {
            returns = new Returns();
            RETURNING.set(returns);
        }
        returns.clear();
        return true;
    }

    private static final ClassValue<Boolean> EXTENDS_TRUSTED_POOL = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                if (HappensBefore.isTrustedPool(c.getName())) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    /**
     * Called after an access, to a field, an array element or an instance {@code SelfGuard} judges
     * (a collection, a {@code StringBuilder}, #2208), was stamped with the thread's clock (#2141). While the thread is
     * inside a factory's {@code passivateObject} or {@code validateObject} that a confirmed pool's
     * {@code returnObject} called for an object this thread gave back, the access is released again
     * with that object: the pool's idle deque orders it before the next borrower takes the object.
     * Only that call counts: the {@code returnObject} frame must be the one the woven call site
     * made, its caller at the instruction after the hook's, with the callback directly above it.
     * Work the pool does after offering the object idle ({@code reuseCapacity}), another pool's
     * {@code returnObject} the agent did not see, and anything after the return has ended add
     * nothing; the first access that finds the return ended forgets it.
     *
     * <p>Costs one volatile read until a pool took something back. After that, on a thread with a
     * return in progress, one stack walk per access from the access down to the woven call site,
     * which stops there, or goes on to the bottom of the stack when that method has moved on (at
     * most {@link #MAX_WALK} frames), and a clock release per access in the callback; each offer on
     * such a thread also walks to forget returns that ended. Limits, each
     * of which only keeps a finding: more than {@link Returns#MAX} nested returns, a recursion
     * through a callback from the same instruction, and an access more than {@link #MAX_WALK}
     * frames above the call site.
     */
    public static void accessStamped() {
        if (!returnsSeen) {
            return;
        }
        Returns returns = RETURNING.get();
        while (returns != null && returns.size > 0) {
            int verdict = walk(returns);
            if (verdict == CUT) {
                returns.blind = true;
                verdict = GONE;
            }
            if (verdict != GONE) {
                // RUNNING and AMBIGUOUS release nothing and keep the mark.
                if (verdict == CALLBACK) {
                    Object returned = ((WeakReference<?>) returns.objects[returns.size - 1]).get();
                    if (returned != null) {
                        HappensBefore.release(returned);
                    }
                }
                return;
            }
            returns.pop();
        }
    }

    /**
     * The entry of a factory's woven {@code activateObject} or {@code validateObject}, the borrow
     * side's mirror of {@link #accessStamped} (#2208). Inside a trusted pool's {@code borrowObject}
     * the idle deque has handed the object over, but the woven take comes only after the call, so
     * the callback's accesses would be stamped with no order after the previous owner's. The thread
     * therefore acquires what was released with the object here as well. The take still follows and
     * still starts the new owner's generation; nothing else is recorded.
     *
     * <p>Only a callback {@code borrowObject} itself called counts: the evictor and
     * {@code addObject} call the same methods on an object nobody borrowed, and a factory that
     * hands the call on to another factory has already acquired in its own, woven, callback.
     *
     * <p>Costs one volatile read until a pool took something back; then a walk of the few frames
     * down to the caller, and, for a borrow, one reflective {@code getObject}.
     *
     * @param pooled the {@code PooledObject} the callback was given; anything else adds nothing
     */
    public static void callbackEntered(@Nullable Object pooled) {
        if (!returnsSeen || pooled == null || !FRAMES.walk(frames -> calledByABorrow(frames.iterator()))) {
            return;
        }
        MethodHandle getObject = GET_OBJECT.get(pooled.getClass()).orElse(null);
        if (getObject == null) {
            return;
        }
        try {
            HappensBefore.acquire((Object) getObject.invoke(pooled));
        } catch (Throwable e) { // NOPMD AvoidCatchingThrowable, EmptyCatchBlock - a wrapper that fails to answer must not fail the borrow
            // Nothing acquired: the callback's accesses keep their finding.
        }
    }

    /** {@return whether the frame below the callback, the first below the hooks, is a trusted pool's {@code borrowObject}} */
    private static boolean calledByABorrow(Iterator<StackWalker.StackFrame> frames) {
        while (frames.hasNext()) {
            if (!isHookFrame(frames.next().getClassName())) {
                break; // the callback itself
            }
        }
        if (!frames.hasNext()) {
            return false;
        }
        StackWalker.StackFrame caller = frames.next();
        return "borrowObject".equals(caller.getMethodName()) && HappensBefore.isTrustedPool(caller.getClassName());
    }

    /** Per wrapper class, {@code getObject} of the {@code PooledObject} interface it implements; empty for any other. */
    private static final ClassValue<Optional<MethodHandle>> GET_OBJECT = new ClassValue<>() {
        @Override
        protected Optional<MethodHandle> computeValue(Class<?> type) {
            try {
                Class<?> wrapper = pooledObject(type);
                return wrapper == null ? Optional.empty()
                        : Optional.of(MethodHandles.publicLookup().unreflect(wrapper.getMethod("getObject")));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) { // NOPMD AvoidCatchingGenericException - a wrapper that cannot be read names no object
                return Optional.empty();
            }
        }
    };

    /** {@return the commons-pool2 {@code PooledObject} interface {@code type} is or implements, or {@code null}} */
    private static @Nullable Class<?> pooledObject(Class<?> type) {
        if (type.isInterface() && type.getName().endsWith(".pool2.PooledObject")) {
            return type;
        }
        for (Class<?> implemented : type.getInterfaces()) {
            Class<?> found = pooledObject(implemented);
            if (found != null) {
                return found;
            }
        }
        Class<?> superclass = type.getSuperclass();
        return superclass == null ? null : pooledObject(superclass);
    }

    /** Pops every innermost return whose call has ended. */
    private static void forgetEnded(Returns returns) {
        while (returns.size > 0) {
            int verdict = walk(returns);
            if (verdict == CUT) {
                returns.blind = true;
            } else if (verdict != GONE) {
                return;
            }
            returns.pop();
        }
    }

    private static int walk(Returns returns) {
        return FRAMES.walk(frames -> inside(frames.iterator(), returns));
    }

    /**
     * Frames {@link #inside} reads before it gives up and calls the return ended: deep enough for a
     * factory callback's own calls, short of the runner's and JUnit's frames below a body.
     */
    private static final int MAX_WALK = 64;

    /** {@link #inside}: the innermost return has ended. */
    private static final int GONE = 0;

    /** {@link #inside}: the innermost return is still running, outside its factory callback. */
    private static final int RUNNING = 1;

    /** {@link #inside}: the access is in the factory callback the innermost return made. */
    private static final int CALLBACK = 2;

    /**
     * {@link #inside}: the method that made the innermost return is on the stack twice, a recursion
     * through a factory callback, and which frame made it cannot be told: release nothing, forget
     * nothing.
     */
    private static final int AMBIGUOUS = 3;

    /** {@link #inside}: {@link #MAX_WALK} frames read without finding the frame: treated as gone. */
    private static final int CUT = 4;

    /**
     * Walks down from the access to the frame that made the innermost return's woven call, and
     * stops there, so the walk is as deep as the access is above that frame, and never past
     * {@link #MAX_WALK} frames: a frame not found by then counts as gone, which only keeps a
     * finding.
     *
     * <p>When that method's first frame has moved on, a deeper frame of it may still be at the call,
     * a recursion through a factory callback, so the walk goes on looking for one. Taking the
     * moved-on frame for the end of the return would forget the outer return's mark from inside
     * the inner call, and {@link Returns#push} would then mark the inner return, which the outer
     * frame matches once the inner one has ended (#2141 fourth review).
     *
     * @return {@link #GONE} when that frame is no longer at the pool call (or is not on the stack),
     *     {@link #CALLBACK} when the frame above it is the trusted pool's {@code returnObject} and the
     *     one above that a {@code passivateObject} or {@code validateObject}, {@link #AMBIGUOUS} when
     *     the first frame of that method is elsewhere but a deeper one is at the pool call, else
     *     {@link #RUNNING}
     */
    private static int inside(Iterator<StackWalker.StackFrame> frames, Returns returns) {
        StackWalker.StackFrame above = null;
        StackWalker.StackFrame twoAbove = null;
        int call = returns.calls[returns.size - 1];
        int read = 0;
        for (; read < MAX_WALK && frames.hasNext(); read++) {
            StackWalker.StackFrame frame = frames.next();
            if (returns.madeBy(frame)) {
                if (frame.getByteCodeIndex() == call && above != null && isPoolReturn(above)) {
                    return twoAbove != null && isFactoryCallback(twoAbove) ? CALLBACK : RUNNING;
                }
                above = frame;
                read++;
                break;
            }
            twoAbove = above;
            above = frame;
        }
        if (read >= MAX_WALK) {
            return CUT; // not found within reach: forgotten, which only keeps findings
        }
        if (above == null || !returns.madeBy(above)) {
            return GONE; // the method that made the return is not on the stack
        }
        // That method's first frame has moved on. A deeper frame of it still at the pool call is a
        // recursion through a factory callback: the mark may belong to either.
        for (; read < MAX_WALK && frames.hasNext(); read++) {
            StackWalker.StackFrame frame = frames.next();
            if (frame.getByteCodeIndex() == call && returns.madeBy(frame) && isPoolReturn(above)) {
                return AMBIGUOUS;
            }
            above = frame;
        }
        return read >= MAX_WALK ? CUT : GONE;
    }

    private static final StackWalker FRAMES = StackWalker.getInstance();

    /**
     * The bytes of the hook's {@code INVOKESTATIC}, which both pool weavers insert as the last
     * instruction before the {@code returnObject} call (PoolHandOffWeaver.offerReturned).
     */
    private static final int INVOKESTATIC_LENGTH = 3;

    /**
     * {@return the frame that made the woven call, the first below the hooks, or {@code null} when
     * there is none or when the same method, deeper on the stack, is still in a pool's
     * {@code returnObject} called from the same instruction}: a recursion through a factory callback,
     * whose returns cannot be told apart, so every mark is forgotten and none is made.
     *
     * <p>That scan runs only while the thread is {@link Returns#blind}: with every return in progress
     * marked, {@link Returns#push} already refuses a second one from a live instruction. A scan that
     * reaches the bottom of the stack with no trusted pool's {@code returnObject} below clears it; one
     * cut short at {@link #MAX_WALK} frames makes no mark, since a recursion further down is not
     * ruled out. A thread deeper than that stays blind, which only keeps findings.
     */
    private static StackWalker.@Nullable StackFrame callSite(Returns returns) {
        return FRAMES.walk(frames -> {
            Iterator<StackWalker.StackFrame> it = frames.iterator();
            StackWalker.StackFrame found = null;
            int read = 0;
            while (it.hasNext() && read < MAX_WALK) {
                StackWalker.StackFrame frame = it.next();
                read++;
                if (!isHookFrame(frame.getClassName())) {
                    found = frame;
                    break;
                }
            }
            if (found == null || !returns.blind) {
                return found;
            }
            int call = found.getByteCodeIndex() + INVOKESTATIC_LENGTH;
            StackWalker.StackFrame above = found;
            boolean poolBelow = false;
            for (; read < MAX_WALK && it.hasNext(); read++) {
                StackWalker.StackFrame frame = it.next();
                if (isPoolReturn(above)) {
                    poolBelow = true;
                    if (frame.getByteCodeIndex() == call
                            && frame.getMethodName().equals(found.getMethodName())
                            && frame.getClassName().equals(found.getClassName())) {
                        returns.clear();
                        return null;
                    }
                }
                above = frame;
            }
            if (it.hasNext()) {
                return null; // cut short: a recursion further down cannot be ruled out, so no mark
            }
            if (!poolBelow) {
                returns.blind = false; // no return in progress anywhere below: every mark is sound again
            }
            return found;
        });
    }

    private static boolean isHookFrame(String className) {
        return AgentPoolHooks.class.getName().equals(className) || REGISTRY.equals(className)
                || FIELD_EVENTS.equals(className) || HAND_OFF_EVENTS.equals(className);
    }

    private static boolean isPoolReturn(StackWalker.StackFrame frame) {
        return "returnObject".equals(frame.getMethodName()) && HappensBefore.isTrustedPool(frame.getClassName());
    }

    private static boolean isFactoryCallback(StackWalker.StackFrame frame) {
        String method = frame.getMethodName();
        return "passivateObject".equals(method) || "validateObject".equals(method);
    }

    /**
     * A woven access to {@code qualifiedName} on {@code receiver}, a field or, without
     * {@code fields=true}, an accessor (#2201): a use of the receiver, when a pool lent it.
     *
     * @param receiver      the object whose field was accessed or method called; {@code null} records nothing
     * @param staticField   whether the field is static, which belongs to no pooled object
     * @param qualifiedName the field or method, {@code declaringClass.name}, for the report
     */
    public static void accessed(@Nullable Object receiver, boolean staticField, String qualifiedName) {
        if (!poolLent || receiver == null || staticField) {
            return;
        }
        PooledObjectUseAfterReturnDetector detector = AsyncTestContext.currentPooledObjectUseAfterReturnDetector();
        if (detector == null) {
            return;
        }
        // Without fields=true the only accesses there are come from the accessor advice, at a method's entry.
        if (TelemetryRegistry.agentOptionsNotSet().contains("fields")) {
            detector.recordMethodUse(receiver, qualifiedName);
        } else {
            detector.recordFieldUse(receiver, qualifiedName);
        }
    }

    /**
     * The entry of a method of {@code receiver} that is neither a getter nor a setter, without
     * {@code fields=true} (#2207): a use of the receiver, when a pool lent it.
     *
     * @param receiver      the object the method runs on; {@code null} records nothing
     * @param qualifiedName the method, {@code declaringClass.name}, for the report
     */
    public static void called(@Nullable Object receiver, String qualifiedName) {
        if (!poolLent || receiver == null) {
            return;
        }
        PooledObjectUseAfterReturnDetector detector = AsyncTestContext.currentPooledObjectUseAfterReturnDetector();
        if (detector != null) {
            detector.recordMethodUse(receiver, qualifiedName);
        }
    }
}
