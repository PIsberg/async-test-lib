package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who comes after the threads that shut a pool down and stopped it, by the hooks alone, and who does not (#2290). */
@Timeout(120)
class EndedPoolHooksTest {

    /** Updated by one thread after the other: as "ordered" where the second comes after the first, else as "racy". */
    private static final class Box {
        private final RaceConditionDetector detector = new RaceConditionDetector();
        private int value;

        void update(String field) {
            detector.recordFieldRead(this, field);
            value++;
            detector.recordFieldWrite(this, field);
        }

        List<String> reported() {
            String report = detector.analyzeRaceConditions().toString();
            return List.of("ordered", "racy").stream().filter(field -> report.contains("." + field + ": ")).toList();
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private static final class Running {
        private final AtomicReference<@Nullable Throwable> failed = new AtomicReference<>();
        private final Thread thread;

        Running(Step step) {
            thread = new Thread(() -> {
                try {
                    step.run();
                } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                    failed.set(thrown);
                }
            });
            thread.start();
        }

        void end() throws InterruptedException {
            thread.join();
            assertNull(failed.get(), () -> "a step failed: " + failed.get());
        }
    }

    private static void inTurn(Step... steps) throws InterruptedException {
        for (Step step : steps) {
            new Running(step).end();
        }
    }

    private static void await(CountDownLatch latch) {
        boolean interrupted;
        do { // a task that goes on when its pool is stopped
            try {
                assertTrue(latch.await(30, TimeUnit.SECONDS));
                interrupted = false;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        } while (interrupted);
    }

    /** Gives {@code pool} a task that lasts until {@code end}. */
    private static void keepBusy(ExecutorService pool, CountDownLatch end) {
        CountDownLatch begun = new CountDownLatch(1);
        pool.execute(() -> {
            begun.countDown();
            await(end);
        });
        await(begun);
    }

    private static List<ExecutorService> pools() {
        return List.of(new ScheduledThreadPoolExecutor(1), new ForkJoinPool(1), Executors.newSingleThreadExecutor());
    }

    @SuppressWarnings("unchecked")
    private static <T> T erased(Object value) {
        return (T) value;
    }

    @Test
    @DisplayName("whoever finds a pool ended comes after the one that stopped it, once another had shut it down; one that finds it shut down does not")
    void aStopAfterAShutdownOrders() throws InterruptedException {
        List<Consumer<ExecutorService>> finds = List.of(pool -> {
            while (!AgentConcurrencyUtilHooks.isTerminated(pool)) {
                Thread.onSpinWait();
            }
        }, pool -> {
            try {
                assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }, AgentConcurrencyUtilHooks::closeExecutor);
        for (Consumer<ExecutorService> find : finds) {
            for (ExecutorService pool : pools()) {
                Box box = new Box();
                CountDownLatch end = new CountDownLatch(1);
                keepBusy(pool, end);
                inTurn(() -> AgentConcurrencyUtilHooks.shutdown(pool), () -> {
                    box.update("ordered");
                    box.update("racy");
                    AgentConcurrencyUtilHooks.shutdownNow(pool);
                    end.countDown();
                }, () -> {
                    assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
                    box.update("racy");
                    find.accept(pool);
                    box.update("ordered");
                });
                assertEquals(List.of("racy"), box.reported(), "way " + finds.indexOf(find) + ", " + pool);
            }
        }
    }

    @Test
    @DisplayName("whoever stops a pool that was stopped already, or has ended, comes before nobody")
    void aSecondStopOrdersNobody() throws InterruptedException {
        for (boolean stopped : List.of(false, true)) {
            for (ExecutorService pool : pools()) {
                Box box = new Box();
                CountDownLatch end = new CountDownLatch(1);
                keepBusy(pool, end);
                inTurn(() -> {
                    box.update("ordered");
                    if (stopped) {
                        AgentConcurrencyUtilHooks.shutdownNow(pool);
                    } else {
                        AgentConcurrencyUtilHooks.shutdown(pool);
                        end.countDown();
                        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
                    }
                }, () -> {
                    box.update("racy");
                    AgentConcurrencyUtilHooks.shutdownNow(pool);
                    end.countDown();
                }, () -> {
                    assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
                    box.update("ordered");
                    box.update("racy");
                });
                assertEquals(List.of("racy"), box.reported(), "stopped: " + stopped + ", " + pool);
            }
        }
    }

    @Test
    @DisplayName("whoever finds a periodic task cancelled that a shutdown let go on comes after the one that stopped the pool")
    void aPeriodicTaskCancelledByAStopOrders() throws InterruptedException {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        Box box = new Box();
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        AtomicReference<@Nullable Future<?>> scheduled = new AtomicReference<>();
        inTurn(() -> scheduled.set(AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
            begun.countDown();
            await(end);
        }, 0, 1, TimeUnit.MILLISECONDS)), () -> {
            await(begun);
            AgentConcurrencyUtilHooks.shutdown(pool);
        }, () -> {
            box.update("ordered");
            AgentConcurrencyUtilHooks.shutdownNow(pool);
            end.countDown();
        }, () -> {
            while (!AgentConcurrencyUtilHooks.isCancelled(scheduled.get())) {
                Thread.onSpinWait();
            }
            box.update("ordered");
        });
        assertEquals(List.of(), box.reported());
    }

    /** One worker that is busy until {@code end}, and room for nothing else. */
    private static ThreadPoolExecutor full(RejectedExecutionHandler handler, CountDownLatch end) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>(), handler);
        keepBusy(pool, end);
        return pool;
    }

    private static final class OwnAbort extends ThreadPoolExecutor.AbortPolicy {
    }

    @Test
    @DisplayName("whoever is refused by a full pool comes after nobody, though the pool is shut down before the refusal is out")
    void aPoolShutDownDuringARefusalOrdersNobody() throws InterruptedException {
        for (boolean ranHere : List.of(false, true)) {
            Box box = new Box();
            CountDownLatch end = new CountDownLatch(1);
            CountDownLatch refusing = new CountDownLatch(1);
            CountDownLatch shutDown = new CountDownLatch(1);
            Runnable outlasts = () -> {
                refusing.countDown();
                await(shutDown);
                throw new RejectedExecutionException("not for the shutdown");
            };
            RejectedExecutionHandler woven = (task, pool) -> {
                AgentConcurrencyUtilHooks.refusing(pool);
                outlasts.run();
            };
            AgentConcurrencyUtilHooks.rejectionHandlerMade(woven);
            ThreadPoolExecutor full = full(ranHere ? new ThreadPoolExecutor.CallerRunsPolicy() : woven, end);
            Running refused = new Running(() -> {
                assertThrows(RejectedExecutionException.class,
                        () -> AgentConcurrencyUtilHooks.execute(full, ranHere ? outlasts : () -> { }));
                box.update("racy");
            });
            await(refusing);
            inTurn(() -> {
                box.update("racy");
                AgentConcurrencyUtilHooks.shutdown(full);
            });
            shutDown.countDown();
            refused.end();
            end.countDown();
            assertEquals(List.of("racy"), box.reported(), "ran here: " + ranHere);
        }
    }

    /** A pool that does something of its own before it lets a shutdown go on. */
    private static final class Waiting extends ThreadPoolExecutor {
        private final Runnable first;

        Waiting(Runnable first) {
            super(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>());
            this.first = first;
        }

        @Override
        public void shutdown() {
            first.run();
            super.shutdown();
        }
    }

    @Test
    @DisplayName("a handler of a pool that is open still comes after nobody, though somebody is about to shut it down")
    void aHandlerOfAnOpenPoolOrdersNobody() throws InterruptedException {
        Box box = new Box();
        CountDownLatch about = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        Waiting pool = new Waiting(() -> {
            about.countDown();
            await(goOn);
        });
        Running shuttingDown = new Running(() -> {
            box.update("racy");
            AgentConcurrencyUtilHooks.shutdown(pool);
        });
        await(about);
        inTurn(() -> {
            AgentConcurrencyUtilHooks.refusing(pool);
            box.update("racy");
        });
        goOn.countDown();
        shuttingDown.end();
        assertEquals(List.of("racy"), box.reported());
    }

    @Test
    @DisplayName("a handler that is given a task since its pool is shut down comes after the shutdown, and so does whoever it refuses")
    void aHandlerComesAfterTheShutdown() throws InterruptedException {
        AtomicReference<Box> shared = new AtomicReference<>(new Box());
        RejectedExecutionHandler woven = (task, pool) -> {
            AgentConcurrencyUtilHooks.refusing(pool);
            shared.getPlain().update("ordered");
            throw new IllegalStateException("shut down");
        };
        AgentConcurrencyUtilHooks.rejectionHandlerMade(woven);
        for (RejectedExecutionHandler handler : List.of(woven, new OwnAbort(), new ThreadPoolExecutor.AbortPolicy(),
                (RejectedExecutionHandler) (task, pool) -> {
                    throw new RejectedExecutionException("by a handler nobody wove");
                })) {
            CountDownLatch end = new CountDownLatch(1);
            ThreadPoolExecutor pool = full(handler, end);
            Box box = new Box();
            shared.setPlain(box);
            inTurn(() -> {
                box.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                assertThrows(RuntimeException.class, () -> AgentConcurrencyUtilHooks.execute(pool, () -> { }));
                box.update("ordered");
            });
            end.countDown();
            assertEquals(List.of(), box.reported(), handler.toString());
        }
    }

    /** A pool that drops what it cannot take, in an {@code execute} woven as the agent does it. */
    private static final class Dropping extends ThreadPoolExecutor {
        private static final MethodHandle EXECUTE;

        static {
            try {
                EXECUTE = MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, "execute",
                        MethodType.methodType(void.class, Runnable.class), Dropping.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        Dropping() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public void execute(Runnable command) {
            try {
                AgentConcurrencyUtilHooks.superExecute(this, command, EXECUTE);
            } catch (RejectedExecutionException dropped) {
                return; // which the caller is not told
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("whoever is refused by a pool that was shut down comes after the shutdown, whatever the call was")
    void everyRefusalOrders() throws InterruptedException {
        Callable<Object> task = () -> "v";
        ForkJoinTask<Object> forked = erased(ForkJoinTask.adapt(task));
        Map<String, Consumer<ScheduledExecutorService>> scheduler = new LinkedHashMap<>();
        scheduler.put("scheduleWithFixedDelay",
                pool -> AgentConcurrencyUtilHooks.scheduleWithFixedDelay(pool, () -> { }, 1, 1, TimeUnit.DAYS));
        Map<String, Consumer<ExecutorService>> any = new LinkedHashMap<>();
        any.put("invokeAll", pool -> asked(() -> AgentConcurrencyUtilHooks.invokeAll(pool, List.of(task))));
        any.put("timed invokeAll", pool -> asked(() -> AgentConcurrencyUtilHooks.invokeAll(pool, List.of(task), 1, TimeUnit.DAYS)));
        any.put("invokeAny", pool -> asked(() -> AgentConcurrencyUtilHooks.invokeAny(pool, List.of(task))));
        any.put("timed invokeAny", pool -> asked(() -> AgentConcurrencyUtilHooks.invokeAny(pool, List.of(task), 1, TimeUnit.DAYS)));
        any.put("runAsync", pool -> AgentConcurrencyUtilHooks.runAsync(() -> { }, pool));
        any.put("supplyAsync", pool -> AgentConcurrencyUtilHooks.supplyAsync(() -> "v", pool));
        any.put("completeAsync", pool -> AgentConcurrencyUtilHooks.completeAsync(new CompletableFuture<>(), () -> "v", pool));
        Map<String, Consumer<ForkJoinPool>> forkJoin = new LinkedHashMap<>();
        forkJoin.put("poolSubmit", pool -> AgentForkJoinHooks.poolSubmit(pool, forked));
        forkJoin.put("poolLazySubmit", pool -> AgentForkJoinHooks.poolLazySubmit(pool, forked));
        forkJoin.put("poolExternalSubmit", pool -> AgentForkJoinHooks.poolExternalSubmit(pool, forked));
        forkJoin.put("poolExecute", pool -> AgentForkJoinHooks.poolExecute(pool, forked));
        forkJoin.put("poolInvoke", pool -> AgentForkJoinHooks.poolInvoke(pool, forked));
        List<String> missed = new ArrayList<>();
        for (String name : scheduler.keySet()) {
            refused(name, new ScheduledThreadPoolExecutor(1), scheduler.get(name), missed);
        }
        for (String name : any.keySet()) {
            for (ExecutorService pool : pools()) {
                refused(name + " on a " + pool.getClass().getSimpleName(), pool, any.get(name), missed);
            }
        }
        for (String name : forkJoin.keySet()) {
            refused(name, new ForkJoinPool(1), forkJoin.get(name), missed);
        }
        assertEquals(List.of(), missed);
    }

    private static void asked(Step call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static <P extends ExecutorService> void refused(String name, P pool, Consumer<P> call, List<String> missed)
            throws InterruptedException {
        Box box = new Box();
        inTurn(() -> {
            box.update("ordered");
            AgentConcurrencyUtilHooks.shutdown(pool);
        }, () -> {
            assertThrows(RejectedExecutionException.class, () -> call.accept(pool), name);
            box.update("ordered");
        });
        if (!box.reported().isEmpty()) {
            missed.add(name);
        }
    }

    @Test
    @DisplayName("a pool whose own execute catches the refusal comes after the shutdown as well")
    void aRefusalCaughtByThePoolOrders() throws InterruptedException {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(Dropping.class.getName());
        for (boolean inARun : List.of(false, true)) { // where the task is wrapped at the super call
            Dropping pool = new Dropping();
            Box box = new Box();
            inTurn(() -> {
                box.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                if (inARun) {
                    AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
                }
                try {
                    AgentConcurrencyUtilHooks.execute(pool, () -> { });
                } finally {
                    if (inARun) {
                        AsyncTestContext.uninstall();
                    }
                }
                box.update("ordered");
            });
            assertEquals(List.of(), box.reported(), "in a run: " + inARun);
        }
    }

    /** A pool whose first shutdown changes nothing. */
    private static final class Reluctant extends ThreadPoolExecutor {
        private final boolean says;
        private boolean asked;

        Reluctant(boolean says) {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            this.says = says;
        }

        @Override
        public void shutdown() {
            if (asked) {
                super.shutdown();
            }
            asked = true;
            if (says && !isShutdown()) {
                throw new UnsupportedOperationException();
            }
        }
    }

    @Test
    @DisplayName("a shutdown that leaves the pool open comes before nobody")
    void aShutdownThatDoesNothingOrdersNobody() throws InterruptedException {
        for (boolean says : List.of(false, true)) {
            Reluctant pool = new Reluctant(says);
            Box box = new Box();
            inTurn(() -> {
                box.update("racy");
                if (says) {
                    assertThrows(UnsupportedOperationException.class, () -> AgentConcurrencyUtilHooks.shutdown(pool));
                } else {
                    AgentConcurrencyUtilHooks.shutdown(pool);
                }
            }, () -> {
                box.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
                box.update("ordered");
                box.update("racy");
            });
            assertEquals(List.of("racy"), box.reported(), "it says so: " + says);
        }
    }

    /** A pool that asks one of its methods by the other, each as the agent weaves it. */
    private static final class AsksItself extends ThreadPoolExecutor {
        AsksItself() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public boolean isTerminated() {
            try {
                return AgentConcurrencyUtilHooks.awaitTermination(this, 0, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("a pool that says whether it has ended by its own awaitTermination is asked no more often than the program asks it")
    void aPoolThatAsksItselfEnds() throws InterruptedException {
        List<Function<ExecutorService, Boolean>> finds = List.of(AgentConcurrencyUtilHooks::isTerminated, pool -> {
            try {
                return AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }, pool -> {
            AgentConcurrencyUtilHooks.closeExecutor(pool);
            return true;
        });
        for (Function<ExecutorService, Boolean> find : finds) {
            AsksItself pool = new AsksItself();
            Box box = new Box();
            assertFalse(AgentConcurrencyUtilHooks.isTerminated(pool));
            inTurn(() -> {
                box.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                assertTrue(find.apply(pool));
                box.update("ordered");
            });
            assertEquals(List.of(), box.reported(), "way " + finds.indexOf(find));
        }
    }
}
