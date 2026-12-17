package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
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
     * Per thread, the object it last gave back to a confirmed pool, held weakly, until an access
     * shows the thread has left that pool's {@code returnObject} (#2141); {@code null} otherwise.
     */
    private static final ThreadLocal<@Nullable WeakReference<Object>> RETURNING = new ThreadLocal<>();

    /** Set once an object went back to a confirmed pool, so an access pays one volatile read until then. */
    private static volatile boolean returnsSeen;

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
        RETURNING.set(new WeakReference<>(offered));
        returnsSeen = true;
        PooledObjectUseAfterReturnDetector detector = AsyncTestContext.currentPooledObjectUseAfterReturnDetector();
        if (detector != null) {
            detector.recordPoolReturned(container, offered);
        }
    }

    /**
     * Called after a woven access was stamped with the thread's clock (#2141). On a thread that just
     * gave an object back to a confirmed pool, an access made inside that pool's own
     * {@code returnObject}, a factory's {@code passivateObject} resetting the object, is released
     * again with the object, so the next borrower is ordered after it as the pool's idle deque
     * orders it; the first access outside that call ends the window. Costs one volatile read until a
     * pool took something back, then one stack walk per return.
     */
    public static void accessStamped() {
        if (!returnsSeen) {
            return;
        }
        WeakReference<Object> pending = RETURNING.get();
        if (pending == null) {
            return;
        }
        Object returning = pending.get();
        if (returning != null && HappensBefore.insidePoolReturn()) {
            HappensBefore.release(returning);
            return;
        }
        RETURNING.remove();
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
