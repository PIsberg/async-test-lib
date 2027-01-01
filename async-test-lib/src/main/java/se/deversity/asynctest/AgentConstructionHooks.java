package se.deversity.asynctest;

import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.CompletableFutureCompletionLeakDetector;
import se.deversity.asynctest.diagnostics.ConstructorSafetyValidator;
import se.deversity.asynctest.diagnostics.SelfGuard;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Hooks the agent inserts around a construction in a woven class, to tell the library what only
 * the constructor call knows.
 *
 * <p>A {@link LinkedHashMap}'s order is the first case (#807). A {@code get} on an
 * access-ordered map, the usual LRU cache, relinks the entry it returns, so it writes the map and
 * one read lock over it guards nothing. Whether a map is access-ordered is a private field of
 * {@code java.util}, which a default JVM does not open to the library, and the three-argument
 * constructor is the only way to set it. So the agent reads it there: before a woven
 * {@code LinkedHashMap(int, float, boolean)} call, which may be a {@code new LinkedHashMap} or a
 * subclass's superclass call, it hands the third argument to
 * {@link #linkedHashMapAccessOrder(boolean)}, and once the call returned it hands the built map to
 * {@link #linkedHashMapConstructed(LinkedHashMap)}.
 *
 * <p>The two halves pair up on one thread with nothing woven between them: the map's own
 * constructor runs in between, and it is JDK code. An argument whose constructor then threw is
 * left behind and overwritten by the next one, since a constructed-hook call is always the one
 * right after its argument's.
 *
 * <p>Unseen: a map built by a constructor reference or reflection, or in a class outside
 * {@code includes=}. Its order stays unknown, which judges its gets as the library did before.
 *
 * <p>A constructor's return is the other case (#791). {@link ConstructorSafetyValidator} is told
 * where a construction starts, by a record call from inside the constructor, and without an end
 * it judges a construction by whether a constructor of the class is still on the constructing
 * thread's stack, which a later instance's constructor answers wrongly. So the agent calls
 * {@link #constructorReturned(Object, String)} before every return of every constructor in a woven
 * class, and {@link #constructorResumed(Object, String)} after a {@code this(...)} delegation,
 * whose callee returned while construction goes on. These run for every object a woven class
 * builds, so they cost a check of an empty map unless a construction is being tracked.
 *
 * <p>A {@code new CompletableFuture<>()} is the third case (#1054): the agent hands the built future
 * to {@link #completableFutureConstructed(CompletableFuture)}, so a future the code never completes
 * is reported without the test recording its creation.
 *
 * <p>A {@code new FutureTask<>(task, value)} is the fourth (#2299): the JDK runs the task where nothing is woven, so the agent
 * has the constructor adapt what {@link #futureTaskAround(Runnable)} gives back for it.
 *
 * @since 1.12.3
 */
@API(status = Status.INTERNAL)
@AIContract(reason = "Called from bytecode the agent inserts, not from source: ConstructionWeaver matches these method names and erased signatures at weave time, so none can change independently of it. These are inserted calls, not substitutions: there is no original operation to perform, and each must hand back exactly what the stack held (linkedHashMapAccessOrder returns its argument unchanged, or the constructor would build a map in the wrong order), except futureTaskAround, which may hand back a Runnable that runs the task (#2299). They run inside user constructors, so they must never throw. constructorReturned and constructorResumed run for every object any woven class builds: while no construction is tracked they must stay a check of an empty map, with no allocation and no stack walk. completableFutureConstructed runs for every new CompletableFuture() in woven code and must cost one context lookup outside a run (#1054); so must completableFutureConstructedIn and completableFutureReturned, which run for every future built in, and everything returned from, a woven method declared to return a future (#1741), or one that returns Object and builds a future (#1804).")
public final class AgentConstructionHooks {

    /**
     * The order argument of the three-argument {@code LinkedHashMap} constructor call this thread
     * is about to make, until the map it builds is handed over.
     */
    private static final ThreadLocal<Boolean> PENDING_ACCESS_ORDER = new ThreadLocal<>();

    private AgentConstructionHooks() {
    }

    /**
     * Called with the third argument of a woven {@code LinkedHashMap(int, float, boolean)} call,
     * right before the call.
     *
     * @param accessOrder the argument: {@code true} builds the map in access order
     * @return {@code accessOrder}, which the constructor call then consumes
     */
    public static boolean linkedHashMapAccessOrder(boolean accessOrder) {
        PENDING_ACCESS_ORDER.set(accessOrder);
        return accessOrder;
    }

    /**
     * Called with the map a woven {@code LinkedHashMap(int, float, boolean)} call just built, and
     * reports its order to {@link SelfGuard}.
     *
     * @param map the built map, a subclass instance for a superclass call; the weaver hands over the
     *            reference the constructor initialised, so it is never {@code null}
     */
    // The constructor call builds exactly this type, and the weaver matches the parameter.
    @SuppressWarnings({"PMD.LooseCoupling", "NonApiType"})
    public static void linkedHashMapConstructed(LinkedHashMap<?, ?> map) {
        Boolean accessOrder = PENDING_ACCESS_ORDER.get();
        if (accessOrder != null) {
            SelfGuard.linkedHashMapBuilt(map, accessOrder);
        }
    }

    /**
     * Called with the task of a woven {@code FutureTask(Runnable, Object)} call, right before the call. One that is a
     * {@code FutureTask} of the program's own then orders whoever finds it done after the thread that ran it through the new
     * one, as {@code Executors.callable} does.
     *
     * @param task the task the program gave, which the constructor refuses when it is {@code null}
     * @return what the constructor is to adapt: {@code task}, or one that runs it
     * @since 1.18.0
     */
    public static @Nullable Runnable futureTaskAround(@Nullable Runnable task) {
        return task == null ? null : FutureTaskRuns.toRun(task);
    }

    /**
     * Called right before a constructor of a woven class returns normally.
     *
     * @param instance       the object the constructor built, {@code this}
     * @param declaringClass the binary name of the class declaring the constructor; the object's
     *                       construction ends only when it is the object's own class, since a
     *                       superclass constructor returns before the subclass's body runs
     */
    public static void constructorReturned(Object instance, String declaringClass) {
        ConstructorSafetyValidator.constructorReturned(instance, declaringClass);
    }

    /**
     * Called right after a {@code this(...)} delegation in a constructor of a woven class: the
     * constructor delegated to has returned, and the one that delegated goes on constructing.
     *
     * @param instance       the object under construction, {@code this}
     * @param declaringClass the binary name of the class declaring both constructors
     */
    public static void constructorResumed(Object instance, String declaringClass) {
        ConstructorSafetyValidator.constructorResumed(instance, declaringClass);
    }

    /**
     * Called with the future a woven {@code new CompletableFuture<>()} just built, in a method that
     * returns a future, or {@code Object}, as a generic one compiles (#1741, #1804). Like {@link #completableFutureConstructed}, and the detector also
     * keeps {@code site}, so a return from the same method can be told from a getter's.
     *
     * @param future the future the constructor initialised, never {@code null}
     * @param site   the method that built it: its class's internal name, its name and descriptor
     * @since 1.15.1
     */
    public static void completableFutureConstructedIn(CompletableFuture<?> future, String site) {
        CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedFutureCreated(future, site);
        }
    }

    /**
     * Called with what a woven method declared to return a future, or one that returns {@code Object}
     * and builds a future (#1804), is about to return (#1741). A future the same method built is handed to the caller, so it counts once it stays pending,
     * even when nothing waits for it.
     *
     * @param returned what the method returns, possibly {@code null} or not a {@code CompletableFuture}
     * @param site     the returning method, spelled as for {@link #completableFutureConstructedIn}
     * @since 1.15.1
     */
    public static void completableFutureReturned(@Nullable Object returned, String site) {
        if (!(returned instanceof CompletableFuture<?> future)) {
            return;
        }
        CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedFutureReturned(future, site);
        }
    }

    /**
     * Called with the future a woven {@code new CompletableFuture<>()} just built (#1054).
     *
     * <p>Hands it to the run's {@code CompletableFutureCompletionLeakDetector}, which learns of its
     * completion from the future itself, so a future the code never completes, typically on an
     * exception path, is reported with no record call, provided something waits for it (#1735). Outside a run, or on a thread the run does
     * not own, this is one context lookup.
     *
     * @param future the future the constructor initialised; the weaver hands over that reference,
     *               so it is never {@code null}
     */
    public static void completableFutureConstructed(CompletableFuture<?> future) {
        CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedFutureCreated(future);
        }
    }
}
