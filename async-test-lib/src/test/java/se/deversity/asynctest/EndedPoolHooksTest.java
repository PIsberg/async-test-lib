package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
            return reported("ordered", "racy");
        }

        List<String> reported(String... fields) {
            String report = detector.analyzeRaceConditions().toString();
            return List.of(fields).stream().filter(field -> report.contains("." + field + ": ")).toList();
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
        }, pool -> {
            if (pool instanceof ForkJoinPool) {
                // On JDK 21 the close of a pool that is stopping returns before the pool has ended, and
                // then orders nobody. Asked of the pool itself, this wait orders nobody either.
                try {
                    assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            AgentConcurrencyUtilHooks.closeExecutor(pool);
        });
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

    @Test
    @DisplayName("whoever finds a periodic task cancelled that a shutdown cancelled comes after nobody who stopped the pool later")
    void aPeriodicTaskCancelledByAShutdownOrders() throws InterruptedException {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
        CountDownLatch end = new CountDownLatch(1);
        keepBusy(pool, end);
        Box box = new Box();
        AtomicReference<@Nullable Future<?>> scheduled = new AtomicReference<>();
        inTurn(() -> scheduled.set(AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> { }, 1, 1, TimeUnit.DAYS)), () -> {
            box.update("ordered");
            AgentConcurrencyUtilHooks.shutdown(pool);
        }, () -> {
            box.update("racy");
            AgentConcurrencyUtilHooks.shutdownNow(pool);
        }, () -> {
            assertTrue(AgentConcurrencyUtilHooks.isCancelled(scheduled.get()));
            box.update("ordered");
            box.update("racy");
        });
        end.countDown();
        assertEquals(List.of("racy"), box.reported());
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
        for (String by : List.of("a handler made here", "a handler by a method reference", "the task, which ran here", "its own execute",
                "a second pool its handler asks", "a full pool its handler asks", "a second pool the task asks, which ran here",
                "a second pool its own execute asks", "its handler, which gave another pool a task")) {
            Box box = new Box();
            CountDownLatch end = new CountDownLatch(1);
            CountDownLatch refusing = new CountDownLatch(1);
            CountDownLatch shutDown = new CountDownLatch(1);
            ThreadPoolExecutor second = full(new ThreadPoolExecutor.AbortPolicy(), end);
            if (!by.startsWith("a full pool")) {
                second.shutdown();
            }
            ScheduledExecutorService audit = Executors.newScheduledThreadPool(1);
            Runnable outlasts = () -> {
                refusing.countDown();
                await(shutDown);
                if (by.contains("gave")) {
                    AgentConcurrencyUtilHooks.execute(audit, () -> { });
                }
                if (by.contains("asks")) {
                    AgentConcurrencyUtilHooks.execute(second, () -> { });
                }
                throw new RejectedExecutionException("not for the shutdown");
            };
            RejectedExecutionHandler woven = (task, pool) -> {
                AgentConcurrencyUtilHooks.refusing(pool);
                outlasts.run();
            };
            if (by.equals("a handler made here")) {
                AgentConcurrencyUtilHooks.rejectionHandlerMade(woven);
            }
            boolean ranHere = by.endsWith("which ran here");
            ThreadPoolExecutor full = by.contains("its own execute") ? new Busy(outlasts)
                    : full(ranHere ? new ThreadPoolExecutor.CallerRunsPolicy() : woven, end);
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
            audit.shutdownNow();
            assertEquals(List.of("racy"), box.reported(), by);
        }
    }

    /** A pool that takes no task, and does not ask whether it is shut down. */
    private static final class Busy extends ThreadPoolExecutor {
        private final Runnable refuses;

        Busy(Runnable refuses) {
            super(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>());
            this.refuses = refuses;
        }

        @Override
        public void execute(Runnable command) {
            refuses.run();
        }
    }

    /** A pool that does something of its own before it lets a shutdown go on. */
    private static final class Waiting extends ThreadPoolExecutor {
        private final Runnable first;

        Waiting(Runnable first, RejectedExecutionHandler handler) {
            super(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>(), handler);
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
        CountDownLatch end = new CountDownLatch(1);
        Waiting pool = new Waiting(() -> {
            about.countDown();
            await(goOn);
        }, (task, full) -> {
            AgentConcurrencyUtilHooks.refusing(full);
            box.update("racy");
        });
        keepBusy(pool, end);
        Running shuttingDown = new Running(() -> {
            box.update("racy");
            AgentConcurrencyUtilHooks.shutdown(pool);
        });
        await(about);
        inTurn(() -> AgentConcurrencyUtilHooks.execute(pool, () -> { }));
        goOn.countDown();
        shuttingDown.end();
        end.countDown();
        assertEquals(List.of("racy"), box.reported());
    }

    @Test
    @DisplayName("a method that takes a task and a pool comes after the shutdown only when the pool called it to refuse the task")
    void onlyWhatThePoolCallsIsItsHandler() throws InterruptedException {
        AtomicReference<Box> shared = new AtomicReference<>(new Box());
        RejectedExecutionHandler inner = (task, pool) -> {
            AgentConcurrencyUtilHooks.refusing(pool);
            shared.getPlain().update("racy");
        };
        RejectedExecutionHandler outer = new RejectedExecutionHandler() {
            @Override
            public void rejectedExecution(Runnable task, ThreadPoolExecutor pool) {
                inner.rejectedExecution(task, pool);
            }
        };
        Map<String, Consumer<ThreadPoolExecutor>> calls = Map.of(
                "the pool", pool -> AgentConcurrencyUtilHooks.execute(pool, () -> { }),
                "the program", pool -> inner.rejectedExecution(() -> { }, pool),
                "a handler that the program calls", pool -> outer.rejectedExecution(() -> { }, pool));
        List<String> ordering = new ArrayList<>();
        for (Map.Entry<String, Consumer<ThreadPoolExecutor>> call : calls.entrySet()) {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>(), outer);
            Box box = new Box();
            shared.setPlain(box);
            inTurn(() -> {
                box.update("racy");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> call.getValue().accept(pool));
            if (box.reported().isEmpty()) {
                ordering.add(call.getKey());
            }
        }
        assertEquals(List.of("the pool"), ordering);
    }

    /** A pool that answers no question but the program's. */
    private static final class Asked extends ThreadPoolExecutor {
        private final List<String> questions = Collections.synchronizedList(new ArrayList<>());

        Asked() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        private RuntimeException asked(String question) {
            questions.add(question);
            return new IllegalStateException(question);
        }

        @Override
        public boolean isShutdown() {
            throw asked("isShutdown");
        }

        @Override
        public boolean isTerminated() {
            throw asked("isTerminated");
        }

        @Override
        public boolean isTerminating() {
            throw asked("isTerminating");
        }

        @Override
        public RejectedExecutionHandler getRejectedExecutionHandler() {
            throw asked("getRejectedExecutionHandler");
        }
    }

    @Test
    @DisplayName("a pool's own answers are not asked for by a hook, though a wrapper of the JDK's is around it")
    void aPoolIsNotAsked() throws InterruptedException {
        for (boolean wrapped : List.of(false, true)) {
            Asked own = new Asked();
            ExecutorService pool = wrapped ? AgentConcurrencyUtilHooks.unconfigurableExecutorService(own) : own;
            inTurn(() -> AgentConcurrencyUtilHooks.shutdown(pool), () -> AgentConcurrencyUtilHooks.shutdownNow(pool), () -> {
                assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.execute(pool, () -> { }));
                assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
            });
            assertEquals(List.of(), own.questions, "wrapped: " + wrapped);
        }
    }

    @Test
    @DisplayName("what was said of a pool while it was open is forgotten when it is asked to take the next task")
    void aRefusalIsNotTakenForAnEarlierOne() throws InterruptedException {
        RejectedExecutionHandler byNobody = (task, pool) -> {
            throw new RejectedExecutionException("by a handler nobody wove");
        };
        Map<String, Consumer<ThreadPoolExecutor>> earlier = Map.of(
                "by a method that takes a task and a pool", AgentConcurrencyUtilHooks::refusing,
                "by a handler it no longer has", pool -> {
                    pool.setRejectedExecutionHandler((task, full) -> AgentConcurrencyUtilHooks.refusing(full));
                    AgentConcurrencyUtilHooks.execute(pool, () -> { });
                    pool.setRejectedExecutionHandler(byNobody);
                });
        for (Map.Entry<String, Consumer<ThreadPoolExecutor>> said : earlier.entrySet()) {
            Box box = new Box();
            CountDownLatch end = new CountDownLatch(1);
            CountDownLatch open = new CountDownLatch(1);
            CountDownLatch shutDown = new CountDownLatch(1);
            ThreadPoolExecutor pool = full(byNobody, end);
            Running refused = new Running(() -> {
                said.getValue().accept(pool);
                open.countDown();
                await(shutDown);
                assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.execute(pool, () -> { }));
                box.update("ordered");
            });
            await(open);
            inTurn(() -> {
                box.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            });
            shutDown.countDown();
            refused.end();
            end.countDown();
            assertEquals(List.of(), box.reported(), said.getKey());
        }
    }

    /** A pool that hands a task on to the JDK's {@code submit}, which nobody wove. */
    private static final class OwnSubmit extends ThreadPoolExecutor {
        OwnSubmit() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public Future<?> submit(Runnable task) {
            return super.submit(task);
        }
    }

    @Test
    @DisplayName("nor is a method that takes a task and a pool believed of a pool that nobody asked since, once the JDK's own handler refuses")
    void whatAMethodSaidOfAnOpenPoolIsNoRefusal() throws InterruptedException {
        Box box = new Box();
        OwnSubmit pool = new OwnSubmit();
        inTurn(() -> {
            AgentConcurrencyUtilHooks.refusing(pool); // static void hand(Runnable task, ThreadPoolExecutor pool)
            inTurn(() -> {
                box.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            });
            assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.submit(pool, () -> { }));
            box.update("ordered");
        });
        assertEquals(List.of(), box.reported());
    }

    /** A pool that refuses a task on its own account while it is paused, whether it is shut down or not. */
    private static final class Pausing extends ThreadPoolExecutor {
        private static final MethodHandle EXECUTE;

        static {
            try {
                EXECUTE = MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, "execute",
                        MethodType.methodType(void.class, Runnable.class), Pausing.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private boolean paused;

        Pausing() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), new DiscardPolicy());
        }

        @Override
        public void execute(Runnable command) {
            if (paused) {
                throw new RejectedExecutionException("paused");
            }
            try {
                AgentConcurrencyUtilHooks.superExecute(this, command, EXECUTE);
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("a thread whose task was dropped without a word comes after nobody, whatever it is told later")
    void aTaskDroppedSilentlyOrdersNobody() throws InterruptedException {
        Map<String, Consumer<Pausing>> later = Map.of(
                "refused by a paused pool", pool -> {
                    pool.paused = true;
                    assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.execute(pool, () -> { }));
                },
                "a method that takes a task and a pool", AgentConcurrencyUtilHooks::refusing);
        for (Map.Entry<String, Consumer<Pausing>> next : later.entrySet()) {
            Box box = new Box();
            Pausing pool = new Pausing();
            inTurn(() -> {
                box.update("racy");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                AgentConcurrencyUtilHooks.execute(pool, () -> { });
                next.getValue().accept(pool);
                box.update("racy");
            });
            assertEquals(List.of("racy"), box.reported(), next.getKey());
        }
    }

    /** A refusal that does not say where it was made. */
    private static final class Traceless extends RejectedExecutionException {
        private static final long serialVersionUID = 1L;

        private final boolean asks;

        Traceless(boolean asks) {
            super("no trace");
            this.asks = asks;
        }

        @Override
        public Throwable fillInStackTrace() {
            return this;
        }

        @Override
        public StackTraceElement[] getStackTrace() {
            return asks ? new StackTraceElement[] {new StackTraceElement("nowhere", "at all", null, 0)} : super.getStackTrace();
        }
    }

    @Test
    @DisplayName("a refusal without a trace orders as any other, and so does one that was thrown before")
    void aRefusalWithoutATraceOrders() throws InterruptedException {
        List<RejectedExecutionException> refusals = List.of(new Traceless(false), new Traceless(true),
                new RejectedExecutionException("made once"));
        Map<String, Consumer<ThreadPoolExecutor>> calls = Map.of(
                "execute", pool -> AgentConcurrencyUtilHooks.execute(pool, () -> { }),
                "submit", pool -> AgentConcurrencyUtilHooks.submit(pool, () -> { }),
                "submit with a result", pool -> AgentConcurrencyUtilHooks.submit(pool, () -> { }, "v"),
                "submit of a function", pool -> AgentConcurrencyUtilHooks.submit(pool, () -> "v"),
                "runAsync", pool -> AgentConcurrencyUtilHooks.runAsync(() -> { }, pool),
                "invokeAll", pool -> asked(() -> AgentConcurrencyUtilHooks.invokeAll(pool, List.of(() -> "v"))));
        List<String> missed = new ArrayList<>();
        for (Map.Entry<String, Consumer<ThreadPoolExecutor>> call : calls.entrySet()) {
            for (RejectedExecutionException refusal : refusals) {
                ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (task, down) -> {
                    throw refusal;
                });
                refused(call.getKey() + ", " + refusals.indexOf(refusal), pool, call.getValue(), missed);
            }
        }
        assertEquals(List.of(), missed);
    }

    /** A pool with an answer of its own to whether it is shut down. */
    private static final class SaysItself extends ThreadPoolExecutor {
        SaysItself() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public boolean isShutdown() {
            return super.isShutdown();
        }
    }

    @Test
    @DisplayName("a refusal of a pool with an isShutdown of its own orders, while its tasks still run and once it has ended")
    void aRefusalByAPoolThatSaysItselfOrders() throws InterruptedException {
        for (boolean busy : List.of(true, false)) {
            CountDownLatch end = new CountDownLatch(1);
            SaysItself pool = new SaysItself();
            if (busy) {
                keepBusy(pool, end);
            }
            List<String> missed = new ArrayList<>();
            refused("busy: " + busy, pool, down -> AgentConcurrencyUtilHooks.execute(down, () -> { }), missed);
            end.countDown();
            assertEquals(List.of(), missed);
        }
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

    /** A pool whose first shutdown changes nothing, but counts, each as the agent weaves it. */
    private static final class Reluctant extends ThreadPoolExecutor {
        private final boolean says;
        private final AtomicInteger asked = new AtomicInteger();

        Reluctant(boolean says) {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            this.says = says;
        }

        private boolean isTheFirst() {
            if (TelemetryRegistry.incrementAndGetAtomicInteger(asked) > 1) {
                return false;
            }
            if (says) {
                throw new UnsupportedOperationException();
            }
            return true;
        }

        @Override
        public void shutdown() {
            if (!isTheFirst()) {
                super.shutdown();
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            return isTheFirst() ? List.of() : super.shutdownNow();
        }
    }

    @Test
    @DisplayName("a shutdown that leaves the pool open comes before nobody")
    void aShutdownThatDoesNothingOrdersNobody() throws InterruptedException {
        List<Consumer<ExecutorService>> ends = List.of(AgentConcurrencyUtilHooks::shutdown, AgentConcurrencyUtilHooks::shutdownNow);
        for (Consumer<ExecutorService> end : ends) {
            for (boolean says : List.of(false, true)) {
                Reluctant pool = new Reluctant(says);
                Box box = new Box();
                inTurn(() -> {
                    box.update("racy");
                    if (says) {
                        assertThrows(UnsupportedOperationException.class, () -> end.accept(pool));
                    } else {
                        end.accept(pool);
                    }
                }, () -> {
                    box.update("ordered");
                    end.accept(pool);
                }, () -> {
                    assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
                    box.update("ordered");
                    box.update("racy");
                });
                assertEquals(List.of("racy"), box.reported(), "way " + ends.indexOf(end) + ", it says so: " + says);
            }
        }
    }

    /** A pool whose {@code shutdownNow} does something of its own first, and then what the agent makes of the super call. */
    private static final class Stopping extends ThreadPoolExecutor {
        private static final MethodHandle SHUTDOWN_NOW;

        static {
            try {
                SHUTDOWN_NOW = MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, "shutdownNow",
                        MethodType.methodType(List.class), Stopping.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private final Runnable first;

        Stopping(Runnable first) {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            this.first = first;
        }

        @Override
        public List<Runnable> shutdownNow() {
            first.run();
            try {
                return AgentConcurrencyUtilHooks.superShutdownNow(this, SHUTDOWN_NOW);
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("whoever finds a pool shut down comes after what its own shutdownNow did before the JDK's")
    void whatAShutdownNowDoesFirstOrders() throws InterruptedException {
        Box box = new Box();
        Stopping pool = new Stopping(() -> box.update("ordered"));
        inTurn(() -> AgentConcurrencyUtilHooks.shutdownNow(pool), () -> {
            assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
            box.update("ordered");
        });
        assertEquals(List.of(), box.reported());
    }

    /** A stage of one source whose function a pool is to run. */
    private interface Staged {
        Object by(CompletableFuture<Object> source, ThreadPoolExecutor pool);
    }

    private static Map<String, Staged> stages() {
        CompletableFuture<Object> never = new CompletableFuture<>();
        CompletableFuture<Object> done = CompletableFuture.completedFuture(1);
        Function<Object, Object> composes = value -> done;
        Map<String, Staged> stages = new LinkedHashMap<>();
        stages.put("thenApplyAsync", (source, pool) -> AgentConcurrencyUtilHooks.thenApplyAsync(source, value -> value, pool));
        stages.put("thenAcceptAsync", (source, pool) -> AgentConcurrencyUtilHooks.thenAcceptAsync(source, value -> { }, pool));
        stages.put("thenRunAsync", (source, pool) -> AgentConcurrencyUtilHooks.thenRunAsync(source, () -> { }, pool));
        stages.put("thenCombineAsync", (source, pool) -> AgentConcurrencyUtilHooks.thenCombineAsync(source, done, (a, b) -> a, pool));
        stages.put("thenAcceptBothAsync", (source, pool) -> AgentConcurrencyUtilHooks.thenAcceptBothAsync(source, done, (a, b) -> { }, pool));
        stages.put("runAfterBothAsync", (source, pool) -> AgentConcurrencyUtilHooks.runAfterBothAsync(source, done, () -> { }, pool));
        stages.put("applyToEitherAsync", (source, pool) -> AgentConcurrencyUtilHooks.applyToEitherAsync(source, never, value -> value, pool));
        stages.put("acceptEitherAsync", (source, pool) -> AgentConcurrencyUtilHooks.acceptEitherAsync(source, never, value -> { }, pool));
        stages.put("runAfterEitherAsync", (source, pool) -> AgentConcurrencyUtilHooks.runAfterEitherAsync(source, never, () -> { }, pool));
        stages.put("thenComposeAsync", (source, pool) -> AgentConcurrencyUtilHooks.thenComposeAsync(source, composes, pool));
        stages.put("whenCompleteAsync", (source, pool) -> AgentConcurrencyUtilHooks.whenCompleteAsync(source, (value, failure) -> { }, pool));
        stages.put("handleAsync", (source, pool) -> AgentConcurrencyUtilHooks.handleAsync(source, (value, failure) -> value, pool));
        stages.put("exceptionallyAsync", (source, pool) -> AgentConcurrencyUtilHooks.exceptionallyAsync(source, failure -> 1, pool));
        stages.put("exceptionallyComposeAsync",
                (source, pool) -> AgentConcurrencyUtilHooks.exceptionallyComposeAsync(source, failure -> done, pool));
        return stages;
    }

    /** Makes {@code source} done, so that the functions of any of {@link #stages} are due. */
    private static void makeDone(CompletableFuture<Object> source, String stage) {
        if (stage.startsWith("exceptionally")) {
            AgentConcurrencyUtilHooks.completeExceptionally(source, new IllegalStateException("the source's own"));
        } else {
            AgentConcurrencyUtilHooks.complete(source, 1);
        }
    }

    private static void failsAsRefused(AtomicReference<@Nullable Object> stage) {
        CompletionException failed = assertThrows(CompletionException.class,
                () -> AgentConcurrencyUtilHooks.join(erased(stage.get())));
        assertInstanceOf(RejectedExecutionException.class, failed.getCause());
    }

    @Test
    @DisplayName("whoever finds a stage failed that a pool did not run since it was shut down comes after the shutdown (#2294)")
    void aRefusedStageOrders() throws InterruptedException {
        List<String> missed = new ArrayList<>();
        for (Map.Entry<String, Staged> one : stages().entrySet()) {
            for (boolean doneBefore : List.of(true, false)) {
                Box box = new Box();
                ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
                CompletableFuture<Object> source = new CompletableFuture<>();
                AtomicReference<@Nullable Object> stage = new AtomicReference<>();
                Step registers = () -> stage.set(one.getValue().by(source, pool));
                Step shutsDown = () -> {
                    box.update("ordered");
                    AgentConcurrencyUtilHooks.shutdown(pool);
                    box.update("racy");
                };
                Step reads = () -> {
                    failsAsRefused(stage);
                    box.update("ordered");
                    box.update("racy");
                };
                Step makesDone = () -> makeDone(source, one.getKey());
                if (doneBefore) { // whoever registers it is refused
                    inTurn(makesDone, shutsDown, registers, reads);
                } else { // whoever makes the source done is
                    inTurn(registers, shutsDown, makesDone, reads);
                }
                if (!List.of("racy").equals(box.reported())) {
                    missed.add(one.getKey() + ", done before: " + doneBefore + ": " + box.reported());
                }
            }
        }
        assertEquals(List.of(), missed);
    }

    @Test
    @DisplayName("whoever finds a stage failed that a full pool refused, or whose function failed, comes after no shutdown (#2294)")
    void aStageThatFailedForAnotherReasonOrdersNobody() throws InterruptedException {
        for (boolean refused : List.of(true, false)) {
            Box box = new Box();
            CountDownLatch end = new CountDownLatch(1);
            ThreadPoolExecutor pool = refused ? full(new ThreadPoolExecutor.AbortPolicy(), end)
                    : new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            AtomicReference<@Nullable Object> stage = new AtomicReference<>();
            inTurn(() -> {
                CompletableFuture<Object> failing = AgentConcurrencyUtilHooks.thenApplyAsync(CompletableFuture.completedFuture(1), value -> {
                    throw new RejectedExecutionException("by the function");
                }, pool);
                stage.set(failing);
                assertThrows(CompletionException.class, failing::join);
            }, () -> {
                box.update("racy");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                failsAsRefused(stage);
                box.update("racy");
            });
            end.countDown();
            assertEquals(List.of("racy"), box.reported(), "refused: " + refused);
        }
    }

    @Test
    @DisplayName("a stage's executor is the JDK's to ask, and the program's own where the stage is of a class of its own (#2294)")
    void theProgramsOwnStageIsGivenItsExecutor() {
        AtomicReference<@Nullable Executor> given = new AtomicReference<>();
        class Own extends CompletableFuture<Object> {
            @Override
            public <U> CompletableFuture<U> thenApplyAsync(Function<? super Object, ? extends U> function, Executor executor) {
                given.set(executor);
                return super.thenApplyAsync(function, executor);
            }
        }
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        try {
            AgentConcurrencyUtilHooks.thenApplyAsync(new Own(), value -> value, pool);
            assertSame(pool, given.get());
            assertThrows(NullPointerException.class,
                    () -> AgentConcurrencyUtilHooks.thenApplyAsync(new CompletableFuture<>(), value -> value, null));
        } finally {
            pool.shutdown();
        }
    }

    /** What the agent makes of the super calls of a pool that has something of its own to do around them. */
    private static final class OwnEnd extends ThreadPoolExecutor {
        private static final MethodHandle CLOSE = superMethod("close", void.class);
        private static final MethodHandle SHUTDOWN_NOW = superMethod("shutdownNow", List.class);
        private static final Map<String, MethodHandle> ASKS = Map.of("isShutdown", superMethod("isShutdown", boolean.class),
                "isTerminating", superMethod("isTerminating", boolean.class), "isTerminated", superMethod("isTerminated", boolean.class));

        private static MethodHandle superMethod(String name, Class<?> returns) {
            try {
                return MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, name, MethodType.methodType(returns), OwnEnd.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private Runnable beforeItsClose = () -> { };
        private Runnable beforeItsStop = () -> { };
        private Runnable whenTerminated = () -> { };

        OwnEnd() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        boolean says(String method) {
            try {
                return switch (method) {
                    case "isShutdown" -> AgentConcurrencyUtilHooks.superIsShutdown(this, ASKS.get(method));
                    case "isTerminating" -> AgentConcurrencyUtilHooks.superIsTerminating(this, ASKS.get(method));
                    default -> AgentConcurrencyUtilHooks.superIsTerminated(this, ASKS.get(method));
                };
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void close() {
            beforeItsClose.run();
            try {
                AgentConcurrencyUtilHooks.superClose(this, CLOSE);
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            beforeItsStop.run();
            try {
                return AgentConcurrencyUtilHooks.superShutdownNow(this, SHUTDOWN_NOW);
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }

        @Override
        protected void terminated() {
            whenTerminated.run();
            AgentConcurrencyUtilHooks.poolTerminating(this);
        }
    }

    @Test
    @DisplayName("a pool that asks itself by a super call how it stands comes after the thread that shut it down (#2294)")
    void aSuperCallThatAsksOrders() throws InterruptedException {
        for (String method : OwnEnd.ASKS.keySet()) {
            for (boolean asks : List.of(true, false)) {
                boolean ended = method.equals("isTerminated");
                Box box = new Box();
                OwnEnd pool = new OwnEnd();
                pool.whenTerminated = () -> box.update("as it ended");
                CountDownLatch end = new CountDownLatch(1);
                keepBusy(pool, end);
                inTurn(() -> {
                    assertFalse(pool.says(method));
                    box.update("ordered");
                    AgentConcurrencyUtilHooks.shutdown(pool);
                    if (ended) {
                        end.countDown();
                        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
                    }
                }, () -> {
                    assertTrue(!asks || pool.says(method));
                    box.update("ordered");
                    if (ended) {
                        box.update("as it ended");
                    }
                });
                end.countDown();
                assertEquals(asks ? List.of() : ended ? List.of("ordered", "as it ended") : List.of("ordered"),
                        box.reported("ordered", "as it ended"), method + ", asks: " + asks);
            }
        }
    }

    @Test
    @DisplayName("whoever finds a pool shut down comes after what its own close did before the JDK's, and not after what comes later (#2294)")
    void whatAPoolsOwnCloseDoesFirstOrders() throws InterruptedException {
        for (boolean interrupted : List.of(false, true)) {
            for (boolean ended : List.of(false, true)) { // an end that terminated() has ordered already, or only a shutdown
                Box box = new Box();
                OwnEnd pool = new OwnEnd();
                pool.beforeItsClose = () -> box.update("ordered");
                inTurn(() -> {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    AgentConcurrencyUtilHooks.closeExecutor(pool);
                    assertEquals(interrupted, Thread.interrupted());
                    box.update("racy");
                }, () -> {
                    assertTrue(ended ? AgentConcurrencyUtilHooks.isTerminated(pool) : AgentConcurrencyUtilHooks.isShutdown(pool));
                    box.update("ordered");
                    box.update("racy");
                });
                assertEquals(List.of("racy"), box.reported(), "interrupted: " + interrupted + ", asks whether it ended: " + ended);
            }
        }
    }

    @Test
    @DisplayName("whoever finds a pool ended comes after what it did as it ended, on the thread that shut it down; one that finds it shut down does not (#2294)")
    void whatAPoolDoesAsItEndsOrders() throws InterruptedException {
        Box box = new Box();
        OwnEnd pool = new OwnEnd();
        pool.whenTerminated = () -> {
            box.update("ordered");
            box.update("racy");
        };
        inTurn(() -> AgentConcurrencyUtilHooks.shutdown(pool), () -> {
            assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
            box.update("racy");
            assertTrue(AgentConcurrencyUtilHooks.isTerminated(pool));
            box.update("ordered");
        });
        assertEquals(List.of("racy"), box.reported());
    }

    @Test
    @DisplayName("whoever finds a pool ended comes after what its own shutdownNow did between its shutdown and its stop; one that finds it shut down does not (#2294)")
    void whatComesBeforeAPoolsOwnStopOrders() throws InterruptedException {
        for (boolean twice : List.of(false, true)) {
            Box box = new Box();
            OwnEnd pool = new OwnEnd();
            CountDownLatch end = new CountDownLatch(1);
            keepBusy(pool, end);
            pool.beforeItsStop = () -> {
                box.update("ordered");
                box.update("racy");
            };
            inTurn(() -> {
                AgentConcurrencyUtilHooks.shutdownNow(pool);
                if (twice) { // which changes nothing any more
                    pool.beforeItsStop = () -> { };
                    box.update("late");
                    AgentConcurrencyUtilHooks.shutdownNow(pool);
                }
            }, () -> {
                end.countDown();
                assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
                box.update("racy");
                assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
                box.update("ordered");
                box.update("late");
            });
            assertEquals(twice ? List.of("racy", "late") : List.of("racy"), box.reported("ordered", "racy", "late"), "twice: " + twice);
        }
    }

    /** A pool that is never closed, and has an answer of its own to whether it has ended. */
    private static final class NeverClosed extends ThreadPoolExecutor {
        NeverClosed() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public boolean isTerminated() {
            return super.isTerminated();
        }

        @Override
        public void close() {
        }
    }

    @Test
    @DisplayName("a close that leaves the pool open comes before nobody, and after none of its tasks")
    void aCloseThatDoesNothingOrdersNobody() throws InterruptedException {
        try (NeverClosed pool = new NeverClosed()) {
            Box closes = new Box();
            Box works = new Box();
            CountDownLatch done = new CountDownLatch(1);
            inTurn(() -> {
                closes.update("racy");
                AgentConcurrencyUtilHooks.closeExecutor(pool);
                AgentConcurrencyUtilHooks.submit(pool, () -> {
                    works.update("racy");
                    done.countDown();
                });
            }, () -> {
                await(done);
                AgentConcurrencyUtilHooks.closeExecutor(pool);
                closes.update("racy");
                works.update("racy");
            });
            assertEquals(List.of("racy"), closes.reported());
            assertEquals(List.of("racy"), works.reported());
            Box ends = new Box();
            inTurn(() -> {
                ends.update("racy");
                AgentConcurrencyUtilHooks.closeExecutor(pool);
            }, () -> {
                ends.update("ordered");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
                ends.update("ordered");
                ends.update("racy");
            });
            assertEquals(List.of("racy"), ends.reported());
        }
    }

    /** A pool that says that it has ended whenever it is asked. */
    private static final class SaysItHasEnded extends ThreadPoolExecutor {
        SaysItHasEnded() {
            super(2, 2, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public boolean isTerminated() {
            return true;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    @Test
    @DisplayName("a pool that says it has ended while it is open, or on its way down, orders nobody after its tasks")
    void aPoolThatSaysSoTooEarlyOrdersNobody() throws InterruptedException {
        for (boolean open : List.of(true, false)) {
            SaysItHasEnded pool = new SaysItHasEnded();
            CountDownLatch end = new CountDownLatch(1);
            keepBusy(pool, end);
            Box box = new Box();
            CountDownLatch done = new CountDownLatch(1);
            inTurn(() -> AgentConcurrencyUtilHooks.submit(pool, () -> {
                box.update("racy");
                done.countDown();
            }), () -> {
                await(done);
                if (!open) {
                    AgentConcurrencyUtilHooks.shutdown(pool);
                }
            }, () -> {
                assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 1, TimeUnit.SECONDS));
                box.update("racy");
            });
            end.countDown();
            AgentConcurrencyUtilHooks.shutdown(pool);
            assertEquals(List.of("racy"), box.reported(), "open: " + open);
        }
    }

    @Test
    @DisplayName("a stop counts after one that did nothing and a shutdown")
    void aStopAfterOneThatDidNothingOrders() throws InterruptedException {
        Reluctant pool = new Reluctant(false);
        CountDownLatch end = new CountDownLatch(1);
        keepBusy(pool, end);
        Box box = new Box();
        inTurn(() -> {
            box.update("racy");
            AgentConcurrencyUtilHooks.shutdownNow(pool);
        }, () -> AgentConcurrencyUtilHooks.shutdown(pool), () -> {
            box.update("ordered");
            AgentConcurrencyUtilHooks.shutdownNow(pool);
            end.countDown();
        }, () -> {
            assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
            box.update("ordered");
            box.update("racy");
        });
        assertEquals(List.of("racy"), box.reported());
    }

    @Test
    @DisplayName("whoever finds a delayed task cancelled comes after the shutdown that did it, or after the stop once the pool was to run it still")
    void aDelayedTaskThatIsCancelledOrders() throws InterruptedException {
        for (boolean runsIt : List.of(true, false)) {
            ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
            pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(runsIt);
            CountDownLatch end = new CountDownLatch(1);
            keepBusy(pool, end);
            Box box = new Box();
            AtomicReference<@Nullable Future<?>> scheduled = new AtomicReference<>();
            inTurn(() -> scheduled.set(AgentConcurrencyUtilHooks.schedule(pool, () -> { }, 1, TimeUnit.DAYS)), () -> {
                box.update("shutdown");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }, () -> {
                box.update("stop");
                AgentConcurrencyUtilHooks.shutdownNow(pool);
                ((Runnable) scheduled.get()).run(); // as a worker does that had it in hand: a pool that is stopped cancels it
            }, () -> {
                assertTrue(AgentConcurrencyUtilHooks.isCancelled(scheduled.get()));
                box.update("shutdown");
                box.update("stop");
            });
            end.countDown();
            assertEquals(runsIt ? List.of() : List.of("stop"), box.reported("shutdown", "stop"), "runs it: " + runsIt);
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
