package se.deversity.asynctest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.ConcurrencyRunnerTest.FakeInvocationContext;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
import se.deversity.asynctest.runner.ConcurrencyRunner;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the runner's system properties change, and what its entry points for callers other than the
 * JUnit extension do (#2334). Every one of these ran untested: the spin barrier was only ever asked
 * for on virtual threads, where the runner ignores it.
 */
class ConcurrencyRunnerSwitchesTest {

    private static final String SPIN_BARRIER = "async-test.spin-barrier.enabled";
    private static final String VALIDATE_JMM = "asynctest.validate.jmm";
    private static final String QUIESCE_GRACE = "async-test.quiesce.grace.ms";
    private static final List<String> PROPERTIES =
            List.of(SPIN_BARRIER, VALIDATE_JMM, QUIESCE_GRACE, "license.mock.mode");

    private final Map<String, String> before = new HashMap<>();
    private final ListAppender<ILoggingEvent> runnerEvents = new ListAppender<>();
    private final Logger runnerLog = (Logger) LoggerFactory.getLogger(ConcurrencyRunner.class);
    private Level levelBefore;

    @BeforeEach
    void rememberTheSwitches() {
        PROPERTIES.forEach(key -> before.put(key, System.getProperty(key)));
        System.setProperty("license.mock.mode", "true");
        levelBefore = runnerLog.getLevel();
        runnerLog.setLevel(Level.DEBUG);
        runnerEvents.start();
        runnerLog.addAppender(runnerEvents);
    }

    @AfterEach
    void putTheSwitchesBack() {
        runnerLog.detachAppender(runnerEvents);
        runnerLog.setLevel(levelBefore);
        before.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    /** The bodies the runs below execute. */
    static final class Bodies {
        final AtomicInteger ran = new AtomicInteger();
        volatile ExecutorService pool;

        void counts() {
            ran.incrementAndGet();
        }

        void leavesAPoolOpen() {
            pool = Executors.newFixedThreadPool(1);
            ExecutorShutdownDetector detector = AsyncTestContext.executorShutdownDetector();
            detector.recordExecutorCreated(pool, "left-open");
            pool.submit(() -> { });
            detector.recordTaskSubmitted(pool);
        }

        /** Until it has ended: a pool still winding down after 200 ms counts as one that outlives the test. */
        void closeThePool() {
            pool.shutdownNow();
            try {
                assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "the pool did not end");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    private final Bodies bodies = new Bodies();

    private FakeInvocationContext call(String body) throws NoSuchMethodException {
        return new FakeInvocationContext(bodies, Bodies.class.getDeclaredMethod(body), List.of());
    }

    private static AsyncTestConfig.Builder platformRun(int threads, int invocations) {
        return AsyncTestConfig.builder().threads(threads).invocations(invocations)
                .useVirtualThreads(false).detectAll(false).detectDeadlocks(false);
    }

    private List<String> eventsStartingWith(String prefix) {
        return List.copyOf(runnerEvents.list).stream().map(ILoggingEvent::getFormattedMessage)
                .filter(event -> event.startsWith(prefix)).toList();
    }

    @Test
    @DisplayName("the spin barrier releases every platform worker of every round")
    void spinBarrierRunsEveryBody() throws Throwable {
        System.setProperty(SPIN_BARRIER, "true");

        ConcurrencyRunner.execute(call("counts"), platformRun(3, 5).build());

        assertEquals(15, bodies.ran.get(), "3 threads times 5 invocations");
    }

    @Test
    @DisplayName("a platform worker spins at the barrier when asked to, and parks otherwise")
    void aPlatformWorkerSpinsOnlyWhenAsked() throws Exception {
        System.setProperty(SPIN_BARRIER, "true");
        assertEquals(Thread.State.RUNNABLE, stateOfALoneWorkerAtTheBarrier(), "spinning, so its core stays hot");

        System.clearProperty(SPIN_BARRIER);
        assertEquals(Thread.State.TIMED_WAITING, stateOfALoneWorkerAtTheBarrier(), "parked in the CyclicBarrier");
    }

    /** {@return the state a worker settles in while it waits for a second one that never comes} */
    private static Thread.State stateOfALoneWorkerAtTheBarrier() throws Exception {
        Method create = ConcurrencyRunner.class.getDeclaredMethod("createBarrier", int.class, long.class, boolean.class);
        create.setAccessible(true);
        Object barrier = create.invoke(null, 2, 60_000L, false);
        Method arrive = java.util.Arrays.stream(barrier.getClass().getMethods())
                .filter(method -> method.getName().equals("arrive")).findFirst().orElseThrow();
        arrive.setAccessible(true);
        Thread worker = new Thread(() -> {
            try {
                arrive.invoke(barrier);
            } catch (ReflectiveOperationException interruptedBelow) {
                // The wait ends when this test interrupts it.
            }
        }, "lone-worker");
        worker.setDaemon(true);
        worker.start();
        try {
            // A worker that parks does so within the second; one that spins never does.
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(1).toNanos();
            while (worker.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            return worker.getState();
        } finally {
            worker.interrupt();
            worker.join(10_000);
        }
    }

    @Test
    @DisplayName("asynctest.validate.jmm checks the runner's own memory model use once per run")
    void theMemoryModelIsValidatedOnRequest() throws Throwable {
        System.clearProperty(VALIDATE_JMM);
        ConcurrencyRunner.execute(call("counts"), platformRun(2, 2).build());
        assertEquals(List.of(), eventsStartingWith("runner.jmm"), "not unless asked");

        System.setProperty(VALIDATE_JMM, "true");
        ConcurrencyRunner.execute(call("counts"), platformRun(2, 2).build());
        assertEquals(List.of("runner.jmm ok=true"), eventsStartingWith("runner.jmm"));
    }

    @Test
    @DisplayName("a quiesce grace that is no duration falls back to the default")
    void anUnusableGraceIsTheDefault() throws Exception {
        System.clearProperty(QUIESCE_GRACE);
        long byDefault = quiesceGrace();
        assertNotEquals(0, byDefault);

        for (String unusable : List.of("soon", "-1", " ")) {
            System.setProperty(QUIESCE_GRACE, unusable);
            assertEquals(byDefault, quiesceGrace(), "for \"" + unusable + "\"");
        }
        System.setProperty(QUIESCE_GRACE, "0");
        assertEquals(0, quiesceGrace(), "0 is a duration: report at once");
    }

    private static long quiesceGrace() throws Exception {
        Method resolve = ConcurrencyRunner.class.getDeclaredMethod("resolveQuiesceGraceMillis");
        resolve.setAccessible(true);
        return (long) resolve.invoke(null);
    }

    @Test
    @DisplayName("executeForCodeIn names a finding after the method unless given a name, and only for its own run")
    void aRunForOtherCodeIsNamedAfterItsMethod() throws Exception {
        AsyncTestConfig gated = platformRun(1, 1).detectExecutorShutdown(true).failOn(FailOn.MEDIUM).build();
        FakeInvocationContext call = call("leavesAPoolOpen");

        String unnamed = findingOf(() -> ConcurrencyRunner.executeForCodeIn(call, gated, String.class));
        String named = findingOf(() -> ConcurrencyRunner.executeForCodeIn(call, gated, String.class, "its own name"));
        String after = findingOf(() -> ConcurrencyRunner.execute(call, gated));

        assertTrue(unnamed.contains("Bodies#leavesAPoolOpen"), unnamed);
        assertTrue(named.contains("Bodies#its own name"), named);
        assertTrue(after.contains("Bodies#leavesAPoolOpen"), "the name went with its run: " + after);
    }

    /** {@return the message a gated run fails with} The pool its body left open is shut down here. */
    private String findingOf(Executable run) {
        try {
            return assertThrows(AssertionError.class, run).getMessage();
        } finally {
            bodies.closeThePool();
        }
    }

    @Test
    @DisplayName("afterTeardown gates the pool teardown left open, once, and nothing it shut down")
    void afterTeardownJudgesWhatIsStillOpen() throws Throwable {
        AsyncTestConfig gated = platformRun(1, 1).detectExecutorShutdown(true).failOn(FailOn.MEDIUM).build();
        assertDoesNotThrow(ConcurrencyRunner::afterTeardown, "no run is held on this thread");

        ConcurrencyRunner.executeBeforeTeardown(call("leavesAPoolOpen"), gated);
        try {
            AssertionError leak = assertThrows(AssertionError.class, ConcurrencyRunner::afterTeardown);
            assertTrue(leak.getMessage().contains("ExecutorShutdownDetector"), leak.getMessage());
            assertDoesNotThrow(ConcurrencyRunner::afterTeardown, "a run is judged once");
        } finally {
            bodies.closeThePool();
        }

        ConcurrencyRunner.executeBeforeTeardown(call("leavesAPoolOpen"), gated);
        bodies.closeThePool();
        assertDoesNotThrow(ConcurrencyRunner::afterTeardown, "teardown shut this one down");
    }

    @Test
    @DisplayName("a judgement deferred past no class is refused")
    void deferringNeedsAClass() throws Throwable {
        assertNull(ConcurrencyRunner.takeTeardown(), "no run is held on this thread");
        ConcurrencyRunner.executeBeforeTeardown(call("leavesAPoolOpen"),
                platformRun(1, 1).detectExecutorShutdown(true).build());
        ConcurrencyRunner.HeldTeardown held = ConcurrencyRunner.takeTeardown();
        bodies.closeThePool();

        assertThrows(IllegalArgumentException.class, () -> held.deferUntilAfterAll(0));
        assertEquals(List.of(), held.deferUntilAfterAll(1), "the pool is shut down, so nothing is left to judge");
    }
}
