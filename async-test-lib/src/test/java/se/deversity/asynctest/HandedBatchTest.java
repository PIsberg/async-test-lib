package se.deversity.asynctest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whom the caller of {@code invokeAll} and {@code invokeAny} comes after, and what the wrapped tasks of these, a
 * one-shot {@code schedule} and {@code completeAsync} show of themselves (#2290). The races between such tasks need
 * the agent: {@code HandedOverTasksWeavingTest}.
 */
@Timeout(60)
class HandedBatchTest {

    private static final class Box {
        int value;
    }

    private final RaceConditionDetector detector = new RaceConditionDetector();
    private final Box box = new Box();
    private final ScheduledExecutorService pool = Executors.newScheduledThreadPool(2);

    @BeforeEach
    void drainWhatTheHooksPublish() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stop() {
        pool.shutdownNow();
        TelemetryRegistry.stop();
    }

    private void write() {
        box.value++;
        detector.recordFieldWrite(box, "value");
    }

    private boolean readIsReported() {
        detector.recordFieldRead(box, "value");
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static void await(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                assertTrue(latch.await(30, TimeUnit.SECONDS));
                break;
            } catch (InterruptedException e) {
                interrupted = true; // a cancelled task here runs on
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("invokeAll orders its caller after each task, one that failed among them")
    void invokeAllComesAfterEach() throws Exception {
        List<Future<Object>> futures = AgentConcurrencyUtilHooks.invokeAll(pool, List.of(() -> "v", () -> {
            write();
            throw new IllegalStateException("mine");
        }));
        assertFalse(readIsReported(), "both had ended");
        assertEquals("v", futures.get(0).get());
        assertEquals("mine", assertThrows(ExecutionException.class, () -> futures.get(1).get()).getCause().getMessage());
    }

    @Test
    @DisplayName("another thread that gets a future of an invokeAll comes after its task")
    void anotherThreadGetsOne() throws Exception {
        CompletableFuture<Future<Object>> handedOn = new CompletableFuture<>();
        Thread caller = new Thread(() -> {
            try {
                handedOn.complete(AgentConcurrencyUtilHooks.invokeAll(pool, List.<Callable<Object>>of(() -> {
                    write();
                    return "v";
                })).get(0));
            } catch (Exception e) {
                handedOn.completeExceptionally(e);
            }
        });
        caller.start();
        assertEquals("v", AgentConcurrencyUtilHooks.get(handedOn.get(30, TimeUnit.SECONDS)));
        assertFalse(readIsReported(), "the get found the task done");
    }

    @Test
    @DisplayName("invokeAny orders its caller after a task that had failed before the one it returned")
    void invokeAnyComesAfterAFailureItSaw() throws Exception {
        ExecutorService one = Executors.newSingleThreadExecutor(); // so the first has ended when the second starts
        try {
            Object value = AgentConcurrencyUtilHooks.invokeAny(one, List.of(() -> {
                write();
                throw new IllegalStateException("mine");
            }, () -> "v"));
            assertEquals("v", value);
            assertFalse(readIsReported(), "invokeAny went on to the second when it had seen the first fail");
        } finally {
            one.shutdownNow();
        }
    }

    @Test
    @DisplayName("invokeAny orders its caller after no task that failed later than the one it returned")
    void invokeAnyDoesNotComeAfterALaterFailure() throws Exception {
        CountDownLatch bothRun = new CountDownLatch(2);
        CountDownLatch returned = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        Object value = AgentConcurrencyUtilHooks.invokeAny(pool, List.of(() -> {
            bothRun.countDown();
            await(bothRun);
            return "v";
        }, () -> {
            bothRun.countDown();
            await(returned);
            write();
            written.countDown();
            throw new IllegalStateException("mine");
        }));
        returned.countDown();
        await(written);
        assertEquals("v", value);
        assertTrue(readIsReported(), "that one still ran when invokeAny returned");
    }

    @Test
    @DisplayName("an invokeAny whose tasks all failed orders its caller after them, and throws as without the agent")
    void invokeAnyWhereAllFailed() {
        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> AgentConcurrencyUtilHooks.invokeAny(pool, List.of(() -> {
                    write();
                    throw new IllegalStateException("mine");
                })));
        assertEquals("mine", thrown.getCause().getMessage());
        assertFalse(readIsReported(), "the exception is the task's own");
    }

    @Test
    @DisplayName("a null task is the executor's to refuse, and the ones before it have been handed over")
    void aNullTask() {
        List<Callable<Object>> tasks = Arrays.asList(() -> "v", null);
        assertThrows(NullPointerException.class, () -> pool.invokeAll(tasks));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.invokeAll(pool, tasks));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.invokeAny(pool, Arrays.asList(null, null)));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.schedule(pool, (Runnable) null, 1, TimeUnit.HOURS));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.completeAsync(new CompletableFuture<>(), null));
        assertThrows(NullPointerException.class,
                () -> AgentConcurrencyUtilHooks.completionSubmit(new ExecutorCompletionService<>(pool), null));
    }

    @Test
    @DisplayName("a future prints the caller's task, not the agent's")
    void theWrapperPrintsAsTheTask() throws Exception {
        class Named implements Callable<Object>, Runnable {
            @Override
            public Object call() {
                return "v";
            }

            @Override
            public void run() {
                call();
            }

            @Override
            public String toString() {
                return "the caller's";
            }
        }
        ScheduledFuture<?> delayed = AgentConcurrencyUtilHooks.schedule(pool, (Runnable) new Named(), 1, TimeUnit.HOURS);
        assertTrue(delayed.toString().contains("the caller's"), delayed.toString());
        ScheduledFuture<?> valued = AgentConcurrencyUtilHooks.schedule(pool, (Callable<Object>) new Named(), 1, TimeUnit.HOURS);
        assertTrue(valued.toString().contains("the caller's"), valued.toString());
    }

    @Test
    @DisplayName("an executor of the user's is handed the caller's own tasks")
    void anExecutorOfTheUsersSeesTheTasks() throws Exception {
        List<Object> seen = new ArrayList<>();
        AbstractExecutorService own = new AbstractExecutorService() {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                seen.add(callable);
                return super.newTaskFor(callable);
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }

            @Override
            public void shutdown() { }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return false;
            }
        };
        Callable<Object> task = () -> "v";
        assertEquals("v", AgentConcurrencyUtilHooks.invokeAll(own, List.of(task)).get(0).get());
        assertEquals("v", AgentConcurrencyUtilHooks.invokeAny(own, List.of(task)));
        ExecutorCompletionService<Object> service = new ExecutorCompletionService<>(own);
        Future<Object> submitted = AgentConcurrencyUtilHooks.completionSubmit(service, task);
        assertSame(submitted, AgentConcurrencyUtilHooks.completionPoll(service));
        assertEquals(List.of(task, task, task), seen);
    }

    @Test
    @DisplayName("a future with a completeAsync of its own is handed the caller's own supplier")
    void aFutureOfTheUsersSeesTheSupplier() {
        List<Object> seen = new ArrayList<>();
        CompletableFuture<Object> own = new CompletableFuture<>() {
            @Override
            public CompletableFuture<Object> completeAsync(java.util.function.Supplier<?> supplier) {
                seen.add(supplier);
                return this;
            }
        };
        java.util.function.Supplier<Object> supplier = () -> "v";
        assertSame(own, AgentConcurrencyUtilHooks.completeAsync(own, supplier));
        assertEquals(List.of(supplier), seen);
    }

    @Test
    @DisplayName("a future two threads completeAsync at once is known to both, whichever work was first")
    void twoCompleteAsyncAtOnce() throws Exception {
        for (int i = 0; i < 300; i++) {
            CompletableFuture<Object> future = new CompletableFuture<>();
            java.util.concurrent.CyclicBarrier meet = new java.util.concurrent.CyclicBarrier(2);
            Thread[] callers = new Thread[2];
            for (int t = 0; t < 2; t++) {
                callers[t] = new Thread(() -> {
                    try {
                        meet.await(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    AgentConcurrencyUtilHooks.completeAsync(future, () -> {
                        Box mine = new Box();
                        detector.recordFieldWrite(mine, "value");
                        return mine;
                    });
                });
                callers[t].start();
            }
            detector.recordFieldRead(AgentConcurrencyUtilHooks.join(future), "value");
            assertFalse(detector.analyzeRaceConditions().hasIssues(), "round " + i);
            for (Thread caller : callers) {
                caller.join();
            }
        }
    }

    @Test
    @DisplayName("what followed a future before its completeAsync comes after the work too, unless something else was first")
    void aCopyMadeBeforeCompleteAsync() throws Exception {
        CompletableFuture<Object> future = new CompletableFuture<>();
        CompletableFuture<Object> copy = AgentConcurrencyUtilHooks.copy(future);
        assertSame(future, AgentConcurrencyUtilHooks.completeAsync(future, () -> {
            write();
            return "v";
        }));
        assertEquals("v", AgentConcurrencyUtilHooks.join(copy));
        assertFalse(readIsReported(), "the work made the future done, and that the copy");

        CountDownLatch goOn = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        CompletableFuture<Object> overtaken = new CompletableFuture<>();
        CompletableFuture<Object> itsCopy = AgentConcurrencyUtilHooks.copy(overtaken);
        CountDownLatch running = new CountDownLatch(1); // else the JDK skips the supplier of a done future
        AgentConcurrencyUtilHooks.completeAsync(overtaken, () -> {
            running.countDown();
            await(goOn);
            write();
            written.countDown();
            return "late";
        }, pool);
        await(running);
        assertTrue(AgentConcurrencyUtilHooks.complete(overtaken, "by hand"));
        assertEquals("by hand", AgentConcurrencyUtilHooks.join(itsCopy));
        goOn.countDown();
        await(written);
        Thread.sleep(50); // the wrapper around the supplier ends too
        assertEquals("by hand", AgentConcurrencyUtilHooks.join(itsCopy));
        assertTrue(readIsReported(), "the work was overtaken and still ran");
    }
}
