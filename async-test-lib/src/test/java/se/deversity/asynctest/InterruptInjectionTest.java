package se.deversity.asynctest;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.runner.ConcurrencyRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code injectInterrupts = true} interrupts one worker per round while it waits inside its body,
 * and fails the round when the body then returns normally with the interrupt flag cleared: the
 * interrupt was lost (#2041). Throwing {@link InterruptedException}, or returning with the flag
 * still set, is how a caller learns of it, and passes.
 */
class InterruptInjectionTest {

    private static final int ROUNDS = 4;

    private static AsyncTestConfig config() {
        return AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .injectInterrupts(true).timeoutMs(60_000).licenseMockMode(true).build();
    }

    /**
     * Where the two bodies of a round wait until one of them is interrupted. A body that sleeps for a
     * fixed time can end before its interrupt comes, since a round draws the delay within the previous
     * body's time: a loaded machine delivered one interrupt in four rounds (#2311).
     */
    private static final class UntilOneIsInterrupted {
        private final AtomicInteger bodies = new AtomicInteger();
        private final CountDownLatch[] interrupted = new CountDownLatch[ROUNDS];

        UntilOneIsInterrupted() {
            Arrays.setAll(interrupted, round -> new CountDownLatch(1));
        }

        /** {@return whether the calling body was the one, with its flag cleared} */
        boolean await() {
            CountDownLatch mine = interrupted[bodies.getAndIncrement() / 2]; // rounds do not overlap
            try {
                mine.await(10, TimeUnit.SECONDS);
                return false;
            } catch (InterruptedException e) {
                mine.countDown();
                return true;
            }
        }
    }

    @Test
    void aBodyThatSwallowsTheInterruptFails() {
        AssertionError e = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config(), () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException swallowed) {
                // neither rethrown nor restored
            }
        }));
        assertTrue(e.getMessage().contains("interrupt") && e.getMessage().contains("lost"), e.getMessage());
        assertTrue(e.getMessage().contains("Thread.sleep"), "names where the worker waited: " + e.getMessage());
    }

    @Test
    void aBodyThatRestoresTheFlagPasses() throws Throwable {
        AtomicInteger interrupted = new AtomicInteger();
        UntilOneIsInterrupted wait = new UntilOneIsInterrupted();
        AsyncTestRunner.run(config(), () -> {
            if (wait.await()) {
                interrupted.incrementAndGet();
                Thread.currentThread().interrupt();
            }
        });
        // A leak into the next round cannot be seen from here, since the pool clears a worker's flag between
        // tasks; InterruptInjectionFlagTest checks that leave() clears it (#2149 review).
        assertEquals(ROUNDS, interrupted.get(), "one interrupt per round");
    }

    @Test
    void aBodyThatLetsInterruptedExceptionOutPasses() throws Throwable {
        AsyncTestRunner.run(config(), () -> Thread.sleep(300));
    }

    @Test
    void aBodyThatWrapsTheInterruptInItsOwnExceptionPasses() throws Throwable {
        AsyncTestRunner.run(config(), () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                throw new IllegalStateException("the call was interrupted"); // no cause: the caller still learns
            }
        });
    }

    @Test
    void aBodyThatSwallowsTheInterruptAndThenFailsAnAssertionStillFails() {
        AssertionError e = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config(), () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException swallowed) {
                throw new AssertionError("the test's own check");
            }
        }));
        assertTrue(e.getMessage().contains("the test's own check"), e.getMessage());
    }

    @Test
    void aRunWhoseBodiesNeverWaitDeliversNoInterruptAndSaysSo() {
        AssertionError e = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config(), () -> {
            long x = 0;
            for (int i = 0; i < 1_000; i++) {
                x += i;
            }
            assertTrue(x > 0);
        }));
        assertTrue(e.getMessage().contains("no interrupt"), e.getMessage());
    }

    @Test
    void aWaitInARendezvousIsNotInterrupted() throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .injectInterrupts(true).timeoutMs(10_000).licenseMockMode(true).build(), () -> {
            if (bodies.getAndIncrement() % 2 == 0) {
                long until = System.nanoTime() + 200_000_000L; // no wait: the peer waits at the rendezvous
                while (System.nanoTime() < until) {
                    Thread.onSpinWait();
                }
            }
            AsyncTestContext.rendezvous(); // an interrupt here would leave the spinner waiting for nobody
            Thread.sleep(300); // the wait the interrupt lands in; let it out
        });
    }

    /**
     * A call that answers an interrupt with a partial result and the flag still set passes the round,
     * since its caller can learn of the interrupt. Whether the result is right only the body can say,
     * and it needs to know that it was the one interrupted (#2078).
     */
    @Test
    void aBodyCanJudgeItsResultByWhetherItWasTheOneInterrupted() throws Throwable {
        AtomicInteger told = new AtomicInteger();
        UntilOneIsInterrupted wait = new UntilOneIsInterrupted();
        AsyncTestRunner.run(config(), () -> {
            assertFalse(AsyncTestContext.interruptInjected(), "nothing waited yet, so nothing was interrupted");
            boolean caught = wait.await();
            if (caught) {
                Thread.currentThread().interrupt();
            }
            if (AsyncTestContext.interruptInjected()) {
                told.incrementAndGet();
            } else {
                assertFalse(caught, "an interrupted body is told");
            }
        });
        // One worker per round, and a worker's answer does not carry over to its next body.
        assertEquals(ROUNDS, told.get(), "told");
    }

    @Test
    void aPartialResultAfterAnInterruptFailsOnceTheBodyAsks() {
        AssertionError e = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config(), () -> {
            int rows = 10;
            try {
                Thread.sleep(300);
            } catch (InterruptedException interrupted) {
                rows = 5; // half the answer, handed back as if it were whole
                Thread.currentThread().interrupt();
            }
            if (AsyncTestContext.interruptInjected()) {
                assertEquals(10, rows, "an interrupted query must fail or be whole");
            }
        }));
        assertTrue(e.getMessage().contains("must fail or be whole"), e.getMessage());
    }

    @Test
    void nothingIsInjectedOutsideARunThatAsksForIt() throws Throwable {
        assertFalse(AsyncTestContext.interruptInjected(), "outside a run");
        AtomicInteger told = new AtomicInteger();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(1).invocations(1).licenseMockMode(true).build(), () -> {
            if (AsyncTestContext.interruptInjected()) {
                told.incrementAndGet();
            }
        });
        assertEquals(0, told.get());
    }

    /**
     * The DEBUG narrative says the run injects interrupts, and where each round's landed (#2079).
     * Pinned here, not in {@code ConcurrencyRunnerLogContractTest}: the injector never interrupts a
     * wait whose first frame outside the JDK is in the runner's package, which that test's bodies are.
     */
    @Test
    void theRunNarratesItsInterrupts() throws Throwable {
        List<String> events = runnerEvents(() -> AsyncTestRunner.run(config(), () -> Thread.sleep(300)));
        String config = events.stream().filter(m -> m.startsWith("runner.config ")).findFirst()
                .orElseThrow(() -> new AssertionError("no runner.config: " + events));
        assertTrue(config.contains(" interrupts=injected "), "the option reached the runner: " + config);
        List<String> rounds = events.stream().filter(m -> m.startsWith("runner.interrupt ")).toList();
        assertEquals(ROUNDS, rounds.size(), "one interrupt event per round: " + events);
        String first = rounds.get(0);
        assertTrue(first.matches("runner\\.interrupt test=\\S+ round=0 target=[01] delivered=true site=\".*"),
            "the test, the round, the worker slot drawn and whether the interrupt landed: " + first);
        assertTrue(first.contains("site=\"Thread.sleep called from InterruptInjectionTest."),
            "the wait it reached, as the lost-interrupt failure names it: " + first);
    }

    /** The agent turns a body's wait into a call of its hook, which is not where the user wrote it (#2218 review). */
    @Test
    void aWaitMadeThroughAnAgentHookIsNamedWhereTheBodyCalledIt() throws Throwable {
        Object monitor = new Object();
        List<String> events = runnerEvents(() -> AsyncTestRunner.run(config(), () -> {
            synchronized (monitor) {
                AgentMonitorHooks.scheduledWait(monitor, 300);
            }
        }));
        String first = events.stream().filter(m -> m.startsWith("runner.interrupt ")).findFirst().orElseThrow();
        assertTrue(first.contains("site=\"Object.wait called from InterruptInjectionTest."), first);
    }

    /** A round whose interrupt found no wait says so, with no site (#2079 review). */
    @Test
    void aRoundThatDeliveredNothingNarratesNoSite() throws Throwable {
        List<String> events = runnerEvents(() -> assertThrows(AssertionError.class,
                () -> AsyncTestRunner.run(config(), () -> assertTrue(System.nanoTime() != 0))));
        List<String> rounds = events.stream().filter(m -> m.startsWith("runner.interrupt ")).toList();
        assertEquals(ROUNDS, rounds.size(), "one interrupt event per round: " + events);
        assertTrue(rounds.stream().allMatch(m -> m.endsWith(" delivered=false site=\"none\"")),
                "no body waited, so no round delivered and none names a wait: " + rounds);
    }

    /** {@return the runner's DEBUG events while {@code action} ran} */
    private static List<String> runnerEvents(org.junit.jupiter.api.function.Executable action) throws Throwable {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger runnerLog = context.getLogger(ConcurrencyRunner.class);
        Level previous = runnerLog.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        runnerLog.setLevel(Level.DEBUG);
        runnerLog.addAppender(appender);
        try {
            action.execute();
        } finally {
            runnerLog.detachAppender(appender);
            appender.stop();
            runnerLog.setLevel(previous);
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void injectionCannotBeCombinedWithAControlledScheduleOrPerturbation() {
        for (AsyncTestConfig.Builder b : new AsyncTestConfig.Builder[] {
                AsyncTestConfig.builder().injectInterrupts(true).controlledSchedule(true),
                AsyncTestConfig.builder().injectInterrupts(true).perturb(true)}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, b::build);
            assertTrue(e.getMessage().contains("injectInterrupts"), e.getMessage());
        }
    }

    @Test
    void theAnnotationReachesTheConfig() throws NoSuchMethodException {
        AsyncTest ann = Annotated.class.getDeclaredMethod("injected").getAnnotation(AsyncTest.class);
        assertTrue(AsyncTestConfig.from(ann).injectInterrupts);
        assertFalse(AsyncTestConfig.builder().build().injectInterrupts, "off by default");
    }

    static final class Annotated {
        @AsyncTest(injectInterrupts = true)
        void injected() {
            // only the annotation is read
        }
    }

    /**
     * The injector must not delay its target: started on the target after the barrier, it made the
     * target reach its body about 100 microseconds after its peer, so a body that hands out roles by
     * arrival gave the target the second role in nearly every round and the first role was never
     * interrupted (#2092).
     */
    @Test
    void bothRolesHandedOutByArrivalAreInterrupted() throws Throwable {
        AtomicInteger arrivals = new AtomicInteger();
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        // On a loaded machine many interrupts miss the sleep, so rounds are added until enough hit it to judge by.
        for (int run = 0; run < ROLE_RUNS && first.get() + second.get() < ROLE_INTERRUPTS; run++) {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROLE_ROUNDS).useVirtualThreads(false)
                    .injectInterrupts(true).timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                boolean isFirst = arrivals.getAndIncrement() % 2 == 0;
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    (isFirst ? first : second).incrementAndGet();
                    Thread.currentThread().interrupt(); // passes the interrupt on
                }
            });
        }
        int interrupted = first.get() + second.get();
        assertTrue(interrupted >= ROLE_INTERRUPTS, "only " + interrupted + " interrupts landed, too few to judge by");
        assertTrue(Math.min(first.get(), second.get()) >= interrupted / 6, "the first arrival was interrupted "
                + first.get() + " times and the second " + second.get() + " times; each role should be about half");
    }

    private static final int ROLE_ROUNDS = 60;
    private static final int ROLE_RUNS = 10;
    /** At an even chance each, one role gets fewer than a sixth of 40 about twice in a million runs. */
    private static final int ROLE_INTERRUPTS = 40;

    /**
     * A target still in its body when the round times out must not spin in its cleanup: close()
     * ends the injection first, and leave() then read the lost race as an interrupt in flight and
     * waited for a delivery that never came, burning a core for the rest of the JVM.
     */
    @Test
    void aTargetThatOutlivesItsRoundTimeoutLeavesWithoutSpinning() throws Exception {
        java.util.Set<Thread> workers = java.util.concurrent.ConcurrentHashMap.newKeySet();
        long bodyNanos = 1_500_000_000L;
        Throwable thrown = assertThrows(Throwable.class, () -> AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(1)
                .useVirtualThreads(false).injectInterrupts(true).timeoutMs(300).licenseMockMode(true).build(), () -> {
            workers.add(Thread.currentThread());
            long end = System.nanoTime() + bodyNanos;
            while (System.nanoTime() - end < 0) {
                Thread.onSpinWait(); // runnable, so never interrupted, and past the round's timeout
            }
        }));
        // A timeout with both bodies running, not "no interrupt delivered": that is the case.
        assertTrue(String.valueOf(thrown.getMessage()).contains("timed out"), String.valueOf(thrown));
        assertEquals(2, workers.size(), "both workers entered their body before the timeout");
        Thread.sleep(3_000); // the bodies have ended and their cleanup has had time to finish
        for (Thread w : workers) {
            boolean inLeave = java.util.Arrays.stream(w.getStackTrace())
                    .anyMatch(f -> f.getClassName().endsWith("RoundInjection") && "leave".equals(f.getMethodName()));
            assertFalse(inLeave, w.getName() + " is still spinning in RoundInjection.leave after its round timed out");
        }
    }
}
