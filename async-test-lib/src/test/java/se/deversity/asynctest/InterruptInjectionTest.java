package se.deversity.asynctest;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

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
    void aBodyThatRestoresTheFlagPassesAndTheFlagDoesNotLeakIntoTheNextRound() throws Throwable {
        AtomicInteger interrupted = new AtomicInteger();
        AsyncTestRunner.run(config(), () -> {
            assertFalse(Thread.currentThread().isInterrupted(), "an injected interrupt leaked into a later body");
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                interrupted.incrementAndGet();
                Thread.currentThread().interrupt();
            }
        });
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
        assertTrue(first.get() >= ROLE_FLOOR && second.get() >= ROLE_FLOOR, "of " + ROLE_ROUNDS
                + " rounds the first arrival was interrupted in " + first.get() + " and the second in " + second.get()
                + "; each role should be about half, and at least " + ROLE_FLOOR);
    }

    private static final int ROLE_ROUNDS = 60;
    private static final int ROLE_FLOOR = 10;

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
        // The round timed out with both bodies running, not "no interrupt delivered": that is the case.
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
