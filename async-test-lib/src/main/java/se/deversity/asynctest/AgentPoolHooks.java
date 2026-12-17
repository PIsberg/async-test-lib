package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.PooledObjectUseAfterReturnDetector;

/**
 * The agent feed of {@code POOLED_OBJECT_USE_AFTER_RETURN} (#2183): the telemetry registry hands
 * over every woven take and offer and every woven field access (in the default mode, every woven
 * getter and setter call, #2201), and the ones that concern a pool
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
 * here, and a take or offer one class lookup; after that, a field access also costs a context
 * lookup and, for a receiver the detector does not track, one map lookup.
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

    /** The library frames between a woven call site and the hooks: skipped to find the call site. */
    private static final String REGISTRY = "se.deversity.asynctest.telemetry.TelemetryRegistry";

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
        if (offered == null || !HappensBefore.lendsAsAPool(container)) {
            return;
        }
        // The pool may still write it, in its passivateObject, before the next borrower can take it.
        Returns returns = RETURNING.get();
        if (returns == null) {
            returns = new Returns();
            RETURNING.set(returns);
        }
        // A return that ended with no access after it is still marked: forget it now, so a loop of
        // returns from one call site keeps one mark, not one per object.
        forgetEnded(returns);
        StackWalker.StackFrame site = callSite();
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
     * Called after a woven access was stamped with the thread's clock (#2141). While the thread is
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
     * which stops there, and a clock release per access in the callback.
     */
    public static void accessStamped() {
        if (!returnsSeen) {
            return;
        }
        Returns returns = RETURNING.get();
        while (returns != null && returns.size > 0) {
            int verdict = walk(returns);
            if (verdict != GONE) {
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

    /** Pops every innermost return whose call has ended. */
    private static void forgetEnded(Returns returns) {
        while (returns.size > 0 && walk(returns) == GONE) {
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
     * Walks down from the access to the frame that made the innermost return's woven call, and
     * stops there, so the walk is as deep as the access is above that frame, and never past
     * {@link #MAX_WALK} frames: a frame not found by then counts as gone, which only keeps a
     * finding.
     *
     * @return {@link #GONE} when that frame is no longer at the pool call (or is not on the stack),
     *     {@link #CALLBACK} when the frame above it is the trusted pool's {@code returnObject} and the
     *     one above that a {@code passivateObject} or {@code validateObject}, else {@link #RUNNING}
     */
    private static int inside(Iterator<StackWalker.StackFrame> frames, Returns returns) {
        StackWalker.StackFrame above = null;
        StackWalker.StackFrame twoAbove = null;
        for (int read = 0; read < MAX_WALK && frames.hasNext(); read++) {
            StackWalker.StackFrame frame = frames.next();
            if (returns.madeBy(frame)) {
                if (frame.getByteCodeIndex() != returns.calls[returns.size - 1]
                        || above == null || !isPoolReturn(above)) {
                    return GONE;
                }
                return twoAbove != null && isFactoryCallback(twoAbove) ? CALLBACK : RUNNING;
            }
            twoAbove = above;
            above = frame;
        }
        return GONE;
    }

    private static final StackWalker FRAMES = StackWalker.getInstance();

    /**
     * The bytes of the hook's {@code INVOKESTATIC}, which both pool weavers insert as the last
     * instruction before the {@code returnObject} call (PoolHandOffWeaver.offerReturned).
     */
    private static final int INVOKESTATIC_LENGTH = 3;

    /** {@return the frame that made the woven call, the first below the hooks, or {@code null}} */
    private static StackWalker.@Nullable StackFrame callSite() {
        return FRAMES.walk(frames -> frames.filter(f -> !isHookFrame(f.getClassName())).findFirst().orElse(null));
    }

    private static boolean isHookFrame(String className) {
        return AgentPoolHooks.class.getName().equals(className) || REGISTRY.equals(className);
    }

    private static boolean isPoolReturn(StackWalker.StackFrame frame) {
        return "returnObject".equals(frame.getMethodName()) && HappensBefore.isTrustedPool(frame.getClassName());
    }

    private static boolean isFactoryCallback(StackWalker.StackFrame frame) {
        String method = frame.getMethodName();
        return "passivateObject".equals(method) || "validateObject".equals(method);
    }

    /**
     * A woven access to {@code qualifiedName} on {@code receiver}, a field or, in the default mode,
     * an accessor (#2201): a use of the receiver, when a pool lent it.
     *
     * @param receiver      the object whose field was accessed; {@code null} records nothing
     * @param staticField   whether the field is static, which belongs to no pooled object
     * @param qualifiedName the field, {@code declaringClass.name}, for the report
     */
    public static void accessed(@Nullable Object receiver, boolean staticField, String qualifiedName) {
        if (!poolLent || receiver == null || staticField) {
            return;
        }
        PooledObjectUseAfterReturnDetector detector = AsyncTestContext.currentPooledObjectUseAfterReturnDetector();
        if (detector != null) {
            detector.recordFieldUse(receiver, qualifiedName);
        }
    }
}
