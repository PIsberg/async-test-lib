package se.deversity.asynctest.extension;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.runner.ConcurrencyRunner;
import se.deversity.vibetags.annotations.AICore;
import se.deversity.vibetags.annotations.AILoadBearing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

import org.jspecify.annotations.Nullable;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.platform.commons.support.AnnotationSupport;
import org.junit.platform.commons.support.HierarchyTraversalMode;

/**
 * Intercepts the execution of the test method and delegates it to the {@link ConcurrencyRunner}.
 * 
 * <p>This interceptor skips the default JUnit invocation and instead runs the test body
 * concurrently across multiple threads to maximize the chance of detecting race conditions.
 * 
 * @since 1.0.0
 */
@AICore(
    sensitivity = "Critical",
    note = "invocation.skip() is intentional — ConcurrencyRunner owns the full N×M execution and must never call invocation.proceed(). Restoring proceed() would run the test body once outside the CyclicBarrier, bypassing all detectors."
)
@API(status = Status.STABLE)
public class AsyncTestInvocationInterceptor implements InvocationInterceptor, AfterEachCallback {

    private final AsyncTest asyncTest;
    private final int threadCount;
    /**
     * Creates a AsyncTestInvocationInterceptor.
     *
     * @param asyncTest the annotation on the test method, supplying the run configuration
     */
    public AsyncTestInvocationInterceptor(AsyncTest asyncTest) {
        this(asyncTest, asyncTest.threads());
    }

    /**
     * Construct with an explicit thread count, used by the schedule-matrix path
     * in {@code @AsyncTest(threadCounts=...)} where each matrix entry runs with
     * its own count.
     *
     * @since 1.6.0
     *
     * @param asyncTest the annotation on the test method, supplying the run configuration
     * @param threadCount thread count to use instead of the annotation value, for a parameterised template
     */
    public AsyncTestInvocationInterceptor(AsyncTest asyncTest, int threadCount) {
        this.asyncTest = asyncTest;
        this.threadCount = threadCount;
    }

    @Override
    @AILoadBearing(
        invariant = "This method calls invocation.skip() and never invocation.proceed().",
        breaksIf = "Someone 'fixes' the apparently-dropped invocation by calling proceed(). The "
                 + "test body then runs once on the JUnit thread, outside the CyclicBarrier and "
                 + "outside AsyncTestContext, so no detector observes it — and because that "
                 + "single run usually passes, the suite goes green while every concurrency "
                 + "check has silently stopped running."
    )
    public void interceptTestTemplateMethod(Invocation<Void> invocation,
                                            ReflectiveInvocationContext<Method> invocationContext,
                                            ExtensionContext extensionContext) throws Throwable {
        // The runner drives all N×M executions via method.invoke() and never calls
        // invocation.proceed() — as the sole InvocationInterceptor we own the execution.
        // Skipping proceed() is valid per JUnit's contract (Fix 6).
        invocation.skip();
        AsyncTestConfig config = AsyncTestConfig.from(asyncTest, threadCount);
        // Only a class with an @AfterEach can close a pool after analysis; elsewhere the verdict
        // is reported inline, as before (#996). The same goes for an @AfterAll, which may stop a
        // class-scoped fixture's threads (#2080). Either may sit on an enclosing class of a @Nested one.
        if (nearestDeclaring(extensionContext, AfterEach.class) == null
                && nearestDeclaring(extensionContext, AfterAll.class) == null) {
            ConcurrencyRunner.execute(invocationContext, config);
        } else {
            try {
                ConcurrencyRunner.executeBeforeTeardown(invocationContext, config);
            } finally {
                // Taken on the thread that ran the test, which under @Timeout(threadMode =
                // SEPARATE_THREAD) is not the one afterEach runs on, so the judgement travels in the
                // invocation's store rather than on a thread (#2087).
                ConcurrencyRunner.HeldTeardown held = ConcurrencyRunner.takeTeardown();
                if (held != null) {
                    extensionContext.getStore(NAMESPACE).put(HELD_TEARDOWN, held);
                }
            }
        }
    }

    /**
     * Reports the executors the run declared that the test's own {@code @AfterEach} methods did not
     * shut down either. JUnit calls an extension's {@code afterEach} after those methods, and the
     * run's analysis came before them, so a pool closed in teardown is judged here (#996).
     *
     * @param context the invocation's extension context
     * @since 1.13.2
     */
    @Override
    public void afterEach(ExtensionContext context) {
        ConcurrencyRunner.HeldTeardown held =
                context.getStore(NAMESPACE).remove(HELD_TEARDOWN, ConcurrencyRunner.HeldTeardown.class);
        if (held == null) {
            return;
        }
        List<ExtensionContext> owners = everyDeclaring(context, AfterAll.class);
        if (owners.isEmpty()) {
            held.judge();
            return;
        }
        // A class-scoped server or client started from the body and stopped in @AfterAll is still
        // alive here; judge it once each such class's store closes, after its methods (#2080), and
        // gate only after the outermost, which may stop what a nested class's @AfterAll left running (#2086).
        List<Runnable> judgements = held.deferUntilAfterAll(owners.size());
        for (int i = 0; i < judgements.size(); i++) {
            heldUntilAfterAll(owners.get(i)).add(judgements.get(i));
        }
    }

    // getOrComputeIfAbsent is deprecated from Jupiter 6.0, but its replacement computeIfAbsent does not
    // exist before 6.0, and the supported range starts at 5.9.3 (docs/BUILDING.md). The key names the
    // context, because a store lookup also finds a parent's value, which closes at another time.
    @SuppressWarnings("deprecation")
    private static HeldUntilAfterAll heldUntilAfterAll(ExtensionContext owner) {
        return java.util.Objects.requireNonNull(owner.getStore(NAMESPACE)
                .getOrComputeIfAbsent(owner.getUniqueId(), k -> new HeldUntilAfterAll(), HeldUntilAfterAll.class));
    }

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(AsyncTestInvocationInterceptor.class);

    /** The invocation store's key for the run's judgement held until after {@code @AfterEach} (#2087). */
    private static final String HELD_TEARDOWN = "heldTeardown";

    private static boolean declares(Class<?> testClass, Class<? extends Annotation> lifecycle) {
        return !AnnotationSupport.findAnnotatedMethods(testClass, lifecycle, HierarchyTraversalMode.TOP_DOWN).isEmpty();
    }

    /**
     * The context of every class around {@code context} that declares a {@code lifecycle} method,
     * nearest first, each found as {@link #nearestDeclaring} finds the first (#2086).
     */
    private static List<ExtensionContext> everyDeclaring(ExtensionContext context,
                                                         Class<? extends Annotation> lifecycle) {
        List<ExtensionContext> found = new ArrayList<>();
        for (ExtensionContext c = nearestDeclaring(context, lifecycle); c != null;
             c = c.getParent().map(p -> nearestDeclaring(p, lifecycle)).orElse(null)) {
            found.add(c);
        }
        return found;
    }

    /**
     * The context of the nearest class around {@code context} that declares a {@code lifecycle}
     * method, or {@code null}: an enclosing class's methods run for a {@code @Nested} test too (#2080).
     * Of the contexts for that class, it is the outermost, because a class template's
     * {@code @AfterAll} runs in the template's own context, after the invocation's has closed. The
     * nearest class, not the outermost: an enclosing class's {@code @AfterAll} runs after the nested
     * class has finished, and may assert on what the nested one's judgement reported.
     */
    private static @Nullable ExtensionContext nearestDeclaring(ExtensionContext context,
                                                               Class<? extends Annotation> lifecycle) {
        for (ExtensionContext c = context; c != null; c = c.getParent().orElse(null)) {
            if (c.getTestMethod().isEmpty() && c.getTestClass().isPresent()
                    && declares(c.getRequiredTestClass(), lifecycle)) {
                ExtensionContext found = c;
                for (ExtensionContext p = c.getParent().orElse(null);
                     p != null && p.getTestClass().equals(c.getTestClass()); p = p.getParent().orElse(null)) {
                    found = p;
                }
                return found;
            }
        }
        return null;
    }

    /**
     * The teardown judgements of every run in one test class or the classes nested in it, held until JUnit closes the class's
     * store, which it does after the class's {@code @AfterAll} methods (#2080). A gate failure is
     * thrown from {@link #close()}, so it fails the class; the first is thrown, the rest suppressed.
     *
     * <p>Jupiter before 5.13 closes only a {@code CloseableResource}, and later versions close an
     * {@code AutoCloseable}, so this is both; a second close finds the queue empty.
     */
    @SuppressWarnings("deprecation") // CloseableResource is deprecated from 5.13, but the only kind 5.9 to 5.12 close
    @AILoadBearing(
        invariant = "Implements both AutoCloseable and the deprecated ExtensionContext.Store.CloseableResource.",
        breaksIf = "The deprecated interface is dropped as cleanup. Jupiter 5.9 to 5.12, which the library "
                 + "supports, close only a CloseableResource, so the judgement held until after @AfterAll "
                 + "never runs there: a thread or pool the class leaks is reported only as a prompt and "
                 + "never fails failOn (ConsumerClassTeardownTest on the junit-compatibility matrix, #2080)."
    )
    private static final class HeldUntilAfterAll implements AutoCloseable, ExtensionContext.Store.CloseableResource {
        private final Queue<Runnable> held = new ConcurrentLinkedQueue<>();

        void add(Runnable judgement) {
            held.add(judgement);
        }

        @Override
        public void close() {
            Throwable first = null;
            for (Runnable judgement = held.poll(); judgement != null; judgement = held.poll()) {
                try {
                    judgement.run();
                } catch (RuntimeException | Error e) { // NOPMD - every held judgement runs; the failures are rethrown below
                    if (first == null) {
                        first = e;
                    } else {
                        first.addSuppressed(e);
                    }
                }
            }
            if (first instanceof Error error) {
                throw error;
            }
            if (first instanceof RuntimeException exception) {
                throw exception;
            }
        }
    }
}
