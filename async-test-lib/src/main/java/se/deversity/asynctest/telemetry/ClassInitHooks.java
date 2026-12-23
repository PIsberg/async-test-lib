package se.deversity.asynctest.telemetry;

import java.util.concurrent.atomic.AtomicInteger;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Knows which threads are running a woven class's static initializer, so that the field accesses
 * it makes, and those of every method it calls, are not recorded (#1616).
 *
 * <p>The JVM runs a static initializer once, on one thread, and makes every other thread that uses
 * the class wait until it has finished. So what it writes is visible to them, but the library sees
 * no lock and no happens-before edge. Lucene's {@code StringField} sets up two {@code FieldType}
 * objects in its static initializer by calling their setters, and those writes were reported as
 * raced. The weaver already leaves a static initializer's own field instructions alone; this
 * extends that to the methods it calls.
 *
 * <p>The agent calls {@link #entered()} at the start of a woven {@code <clinit>} and
 * {@link #exited()} before each of its returns. An exception thrown out of it skips
 * {@code exited()}, so {@link #inside()} checks the depth against the thread's real stack every
 * {@value #RECHECK_EVERY} calls, and a thread is never left marked for good.
 *
 * <p>This class must stay a leaf: it runs inside other classes' static initializers, and if it
 * made a library class initialize there, two initializers waiting on each other would deadlock.
 *
 * @since 1.15.1
 */
@API(status = Status.INTERNAL)
@AIContract(reason = "Called from bytecode the agent rewrites: FieldAccessWeaver inserts calls of entered() and exited(), both ()V, at the start of a woven <clinit> and before each of its returns, matched by name at weave time, and AsyncTestAgent requires this class by name before it weaves a class loader's classes. Runs inside other classes' static initializers, so it must touch nothing but the JDK, must not throw, and must cost one volatile read on every field access while no thread is in one.")
public final class ClassInitHooks {

    /** How many calls of {@link #inside()} pass between checks against the real stack. */
    static final int RECHECK_EVERY = 1024;

    /** How many threads are inside a woven static initializer, so the usual case is one read. */
    private static final AtomicInteger INSIDE = new AtomicInteger();

    /** Per thread: how deep it is in woven static initializers, and calls since the last check. */
    private static final ThreadLocal<int[]> STATE = new ThreadLocal<>();

    private ClassInitHooks() {
    }

    /** Called at the start of a woven static initializer. */
    public static void entered() {
        int[] state = STATE.get();
        if (state == null) {
            state = new int[2];
            STATE.set(state);
        }
        state[0]++;
        INSIDE.incrementAndGet();
    }

    /** Called before each return of a woven static initializer. */
    public static void exited() {
        int[] state = STATE.get();
        if (state != null && state[0] > 0) {
            state[0]--;
            INSIDE.decrementAndGet();
        }
    }

    /** {@return whether the calling thread is running a woven static initializer} */
    public static boolean inside() {
        if (INSIDE.get() == 0) {
            return false;
        }
        int[] state = STATE.get();
        if (state == null || state[0] == 0) {
            return false;
        }
        state[1]++;
        if (state[1] < RECHECK_EVERY) {
            return true;
        }
        state[1] = 0;
        // Unwoven initializers count too, so this can only ever lower the depth, never raise it.
        int onStack = StackWalker.getInstance().walk(frames -> (int) frames
                .filter(frame -> "<clinit>".equals(frame.getMethodName())).count());
        if (onStack < state[0]) {
            INSIDE.addAndGet(onStack - state[0]);
            state[0] = onStack;
        }
        return state[0] > 0;
    }
}
