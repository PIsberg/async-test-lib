package com.example.agentfixture;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * A plain field that work handed over in one of the less common ways touches (#2290). Woven by the e2e test that
 * drives it. The latches between the threads are the test's own, in code that is not woven, so they order nothing.
 */
public class HandedOverBean {

    /** The plain field the work and the caller update. */
    public static final class Box {
        int value;
    }

    /** How the work is handed over. */
    public enum Way {
        INVOKE_ALL, INVOKE_ALL_TIMED, INVOKE_ANY, INVOKE_ANY_TIMED, SCHEDULE_RUNNABLE, SCHEDULE_CALLABLE,
        COMPLETE_ASYNC, COMPLETE_ASYNC_ON_A_POOL, COMPLETION_SERVICE_CALLABLE, COMPLETION_SERVICE_RUNNABLE
    }

    private final Box box = new Box();

    /** Writes, hands over work that updates, waits for it in the way's own manner, and updates again. */
    public int updateOnBothSides(ScheduledExecutorService pool, Way how) throws Exception {
        box.value = 1;
        waitFor(pool, how, () -> ++box.value);
        return ++box.value == 3 ? 1 : -1;
    }

    private static void waitFor(ScheduledExecutorService pool, Way how, Callable<Integer> work) throws Exception {
        switch (how) {
            case INVOKE_ALL -> pool.invokeAll(List.of(work));
            case INVOKE_ALL_TIMED -> pool.invokeAll(List.of(work), 10, TimeUnit.SECONDS);
            case INVOKE_ANY -> pool.invokeAny(List.of(work));
            case INVOKE_ANY_TIMED -> pool.invokeAny(List.of(work), 10, TimeUnit.SECONDS);
            default -> handOver(pool, how, work).get();
        }
    }

    /** Hands one piece of work over in one of the ways that do not wait for it. */
    private static Future<?> handOver(ScheduledExecutorService pool, Way how, Callable<Integer> work)
            throws InterruptedException {
        return switch (how) {
            case SCHEDULE_RUNNABLE -> pool.schedule(() -> {
                run(work);
            }, 1, TimeUnit.MILLISECONDS);
            case SCHEDULE_CALLABLE -> pool.schedule(work, 0, TimeUnit.MILLISECONDS);
            case COMPLETE_ASYNC -> new CompletableFuture<Integer>().completeAsync(() -> run(work));
            case COMPLETE_ASYNC_ON_A_POOL -> new CompletableFuture<Integer>().completeAsync(() -> run(work), pool);
            case COMPLETION_SERVICE_CALLABLE -> {
                CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
                service.submit(work);
                yield service.take();
            }
            case COMPLETION_SERVICE_RUNNABLE -> {
                ExecutorCompletionService<Integer> service = new ExecutorCompletionService<>(pool);
                service.submit(() -> {
                    run(work);
                }, 1);
                yield service.take();
            }
            default -> throw new IllegalArgumentException(how + " waits");
        };
    }

    private static Integer run(Callable<Integer> work) {
        try {
            return work.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Two pieces of work handed over in the given way update with nothing between them. {@code meet} returns once
     * both are there, so each has a thread of its own. The caller returns once both have updated: an {@code invokeAny} returns
     * with the first.
     */
    public int updateInTwoPieces(ScheduledExecutorService pool, Way how, Runnable meet) throws Exception {
        CountDownLatch updated = new CountDownLatch(2);
        Callable<Integer> work = () -> {
            meet.run();
            int now = ++box.value;
            updated.countDown();
            return now;
        };
        switch (how) {
            case INVOKE_ALL -> pool.invokeAll(List.of(work, work));
            case INVOKE_ALL_TIMED -> pool.invokeAll(List.of(work, work), 10, TimeUnit.SECONDS);
            case INVOKE_ANY -> pool.invokeAny(List.of(work, work));
            case INVOKE_ANY_TIMED -> pool.invokeAny(List.of(work, work), 10, TimeUnit.SECONDS);
            case COMPLETION_SERVICE_CALLABLE, COMPLETION_SERVICE_RUNNABLE -> {
                CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
                for (int i = 0; i < 2; i++) {
                    if (how == Way.COMPLETION_SERVICE_CALLABLE) {
                        service.submit(work);
                    } else {
                        service.submit(() -> {
                            run(work);
                        }, 1);
                    }
                }
                service.take().get();
                service.take().get();
            }
            default -> {
                Future<?> one = handOver(pool, how, work);
                Future<?> two = handOver(pool, how, work);
                one.get();
                two.get();
            }
        }
        return updated.await(10, TimeUnit.SECONDS) ? 1 : -1;
    }

    /** How a task is handed over that the scheduler runs over and over. */
    public enum Repeating {
        AT_FIXED_RATE, WITH_FIXED_DELAY
    }

    private static ScheduledFuture<?> repeat(ScheduledExecutorService pool, Repeating how, Runnable work) {
        return switch (how) {
            case AT_FIXED_RATE -> pool.scheduleAtFixedRate(work, 0, 1, TimeUnit.MILLISECONDS);
            case WITH_FIXED_DELAY -> pool.scheduleWithFixedDelay(work, 0, 1, TimeUnit.MILLISECONDS);
        };
    }

    /** Updates while a task is run over and over that updates as well, from the given run on. */
    public int updateBesideARepeatedTask(ScheduledExecutorService pool, Repeating how, int from, Runnable ran, Runnable waitUntilRun) {
        int[] runs = {0};
        repeat(pool, how, () -> {
            if (++runs[0] >= from) {
                ++box.value;
                ran.run();
            }
        });
        waitUntilRun.run();
        return ++box.value;
    }

    /** Writes, has a task update in each of its runs until it fails in the last, and updates once the future says so. */
    public int updateInEachRun(ScheduledExecutorService pool, Repeating how, BooleanSupplier isLast)
            throws InterruptedException {
        box.value = 0;
        Future<?> failing = repeat(pool, how, () -> {
            ++box.value;
            if (isLast.getAsBoolean()) {
                throw new IllegalStateException("enough");
            }
        });
        try {
            failing.get();
            return -1;
        } catch (ExecutionException e) {
            return ++box.value;
        }
    }

    /** Updates once the pool that ran a task over and over has ended. */
    public int updateOnceTheRepeatingEnded(ScheduledExecutorService pool, Repeating how, Runnable ran, Runnable waitUntilRun)
            throws InterruptedException {
        repeat(pool, how, () -> {
            ++box.value;
            ran.run();
        });
        waitUntilRun.run();
        pool.shutdown();
        return pool.awaitTermination(10, TimeUnit.SECONDS) ? ++box.value : -1;
    }

    /** Updates after cancelling a task that has written, and runs until the caller has updated or has ended a run. */
    public int updateAfterCancellingARun(ScheduledExecutorService pool, Repeating how, Runnable wrote, Runnable waitUntilWritten,
                                         Runnable waitUntilUpdated, Runnable updated) throws InterruptedException, ExecutionException {
        Future<?> repeated = repeat(pool, how, () -> {
            ++box.value;
            wrote.run();
            waitUntilUpdated.run();
        });
        waitUntilWritten.run();
        repeated.cancel(false);
        try {
            repeated.get();
            return -1;
        } catch (CancellationException e) {
            return ++box.value;
        } finally {
            updated.run();
        }
    }

    /** Has a task run over and over, and cancels it once it has. */
    public int repeatForAWhile(ScheduledExecutorService pool, Repeating how, Runnable work, Runnable waitUntilRun) {
        Future<?> repeated = repeat(pool, how, work);
        waitUntilRun.run();
        return repeated.cancel(false) ? 1 : -1;
    }

    /** How a task that is run over and over is stopped. */
    public enum Stopping {
        BY_SHUTTING_DOWN, BY_A_CANCEL, BY_A_CANCEL_BEFORE_SHUTTING_DOWN, BY_OTHERS
    }

    /** Updates once the future of a task that updates in every run says that it was cancelled. */
    public int updateOnceStopped(ScheduledExecutorService pool, Repeating how, Stopping by, boolean gets, Runnable ran,
                                 Runnable waitUntilRun, Consumer<Future<?>> others) throws InterruptedException, ExecutionException {
        Future<?> repeated = repeat(pool, how, () -> {
            ++box.value;
            ran.run();
        });
        waitUntilRun.run();
        switch (by) {
            case BY_SHUTTING_DOWN -> pool.shutdown();
            case BY_A_CANCEL -> repeated.cancel(false);
            case BY_A_CANCEL_BEFORE_SHUTTING_DOWN -> {
                repeated.cancel(false);
                pool.shutdown();
            }
            case BY_OTHERS -> others.accept(repeated);
        }
        if (gets) {
            try {
                repeated.get();
                return -1;
            } catch (CancellationException e) {
                return ++box.value;
            }
        }
        while (!repeated.isCancelled()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }

    /** Who runs a {@code FutureTask} of the program's own. */
    public enum Runner {
        EXECUTE, SUBMIT, SCHEDULE, AT_FIXED_RATE, RUN_ASYNC, A_LOOP_OF_ITS_OWN, AS_A_CALLABLE, AS_A_CALLABLE_WITH_A_VALUE,
        IN_ANOTHER_TASK
    }

    /** Updates once a {@code FutureTask} of its own that updates too is done, which nobody told of who runs it. */
    public int updateOnceItsOwnTaskIsDone(ScheduledExecutorService pool, Runner by, boolean gets)
            throws InterruptedException, ExecutionException {
        FutureTask<Integer> own = new FutureTask<>(() -> ++box.value);
        switch (by) {
            case EXECUTE -> pool.execute(own);
            case SUBMIT -> pool.submit(own);
            case SCHEDULE -> pool.schedule(own, 1, TimeUnit.MILLISECONDS);
            case AT_FIXED_RATE -> pool.scheduleAtFixedRate(own, 0, 1, TimeUnit.MILLISECONDS);
            case RUN_ASYNC -> CompletableFuture.runAsync(own, pool);
            case AS_A_CALLABLE -> pool.submit(Executors.callable(own));
            case AS_A_CALLABLE_WITH_A_VALUE -> pool.submit(Executors.callable(own, 1));
            case IN_ANOTHER_TASK -> pool.execute(new FutureTask<>(own, 1));
            case A_LOOP_OF_ITS_OWN -> {
                BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
                new Thread(() -> {
                    try {
                        tasks.take().run();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }).start();
                tasks.add(own);
            }
        }
        if (gets) {
            own.get();
        } else {
            while (!own.isDone()) {
                Thread.onSpinWait();
            }
        }
        return ++box.value;
    }

    /** Updates once a task of its own is done, which updates in its work or in its {@code done()}. Another thread starts it. */
    public int updateOnceItsDoneMethodRuns(boolean onAThread, boolean inDone, Runnable atDone, Runnable updated)
            throws InterruptedException, ExecutionException {
        FutureTask<Integer> own = new FutureTask<>(() -> inDone ? 1 : ++box.value) {
            @Override
            protected void done() {
                if (inDone) {
                    ++box.value;
                }
                atDone.run();
                super.done();
            }
        };
        if (onAThread) {
            new Thread(own).start();
        } else {
            new Thread(() -> {
                Runnable work = own;
                work.run();
            }).start();
        }
        own.get();
        ++box.value;
        updated.run();
        return box.value;
    }

    /** The method that makes a task done and then goes on. */
    public enum GoesOn {
        RUN, SET, SET_EXCEPTION, RUN_AND_RESET, SUPER_RUN_AND_RESET, THE_THREADS_RUN;

        /** {@return whether the work is to fail, which alone makes a task done that is run to be run again} */
        boolean isToFail() {
            return this == SET_EXCEPTION || this == RUN_AND_RESET || this == SUPER_RUN_AND_RESET;
        }
    }

    /** Updates once a task of its own is done, which updates in its work, or after that in the method that made it done. */
    public int updateOnceATaskThatGoesOnIsDone(GoesOn how, boolean onAThread, boolean inTheRest, Runnable rest, Runnable updated)
            throws InterruptedException {
        Callable<Integer> work = () -> {
            if (!inTheRest) {
                ++box.value;
            }
            if (how.isToFail()) {
                throw new IllegalStateException("as asked");
            }
            return 1;
        };
        Runnable more = () -> {
            if (inTheRest) {
                ++box.value;
            }
            rest.run();
        };
        FutureTask<Integer> own = switch (how) { // each with one method of its own, so none speaks for another
            case RUN -> new FutureTask<>(work) {
                @Override
                public void run() {
                    super.run();
                    more.run();
                }
            };
            case SET -> new FutureTask<>(work) {
                @Override
                protected void set(Integer value) {
                    super.set(value);
                    more.run();
                }
            };
            case SET_EXCEPTION -> new FutureTask<>(work) {
                @Override
                protected void setException(Throwable thrown) {
                    super.setException(thrown);
                    more.run();
                }
            };
            case RUN_AND_RESET -> new FutureTask<>(work) {
                @Override
                public void run() {
                    runAndReset();
                    more.run();
                }
            };
            case SUPER_RUN_AND_RESET -> new FutureTask<>(work) {
                @Override
                public void run() {
                    runAndReset();
                }

                @Override
                protected boolean runAndReset() {
                    boolean again = super.runAndReset();
                    more.run();
                    return again;
                }
            };
            case THE_THREADS_RUN -> new FutureTask<>(work);
        };
        if (how == GoesOn.THE_THREADS_RUN) {
            new Thread(own) {
                @Override
                public void run() {
                    super.run();
                    more.run();
                }
            }.start();
        } else if (onAThread) {
            new Thread(own).start();
        } else {
            new Thread(() -> {
                Runnable asked = own;
                asked.run();
            }).start();
        }
        waitFor(own);
        ++box.value;
        updated.run();
        return box.value;
    }

    private static void waitFor(FutureTask<Integer> own) throws InterruptedException {
        try {
            own.get();
        } catch (ExecutionException e) {
            // one of these fails, as asked
        }
    }

    /** A task that nobody runs: whoever has its value sets it. */
    private static final class Promise extends FutureTask<Integer> {
        Promise() {
            super(() -> 0);
        }

        void settle(boolean fails) {
            if (fails) {
                setException(new IllegalStateException("as asked"));
            } else {
                set(1);
            }
        }
    }

    /** Updates once another thread has settled a task of its own, which updates before or after it does. */
    public int updateOnceSettled(boolean fails, boolean after, Runnable over) throws InterruptedException {
        Promise promise = new Promise();
        new Thread(() -> {
            if (!after) {
                ++box.value;
            }
            promise.settle(fails);
            if (after) {
                ++box.value;
            }
            over.run();
        }).start();
        waitFor(promise);
        return ++box.value;
    }

    /** Updates once its own task is settled, beside a thread that updates and then settles that again, for nothing. */
    public int updateBesideASecondSettling(boolean fails, Runnable over, Runnable waitUntilOver) throws InterruptedException {
        Promise promise = new Promise();
        promise.settle(false);
        new Thread(() -> {
            ++box.value;
            promise.settle(fails);
            over.run();
        }).start();
        waitUntilOver.run();
        waitFor(promise);
        return ++box.value;
    }

    /** Runs tasks whose {@code done()} asks for their value. */
    public int askInDone(boolean onAThread, int tasks) throws InterruptedException {
        int[] sum = new int[1];
        for (int i = 0; i < tasks; i++) {
            FutureTask<Integer> own = new FutureTask<>(() -> 1) {
                @Override
                protected void done() {
                    try {
                        sum[0] += get();
                    } catch (InterruptedException | ExecutionException e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
            Thread thread = onAThread ? new Thread(own) : new Thread(() -> own.run());
            thread.start();
            thread.join();
        }
        return sum[0] == tasks ? 1 : -1;
    }

    /** Updates once its own task is done, beside a thread that updates and then runs that task again, for nothing. */
    public int updateBesideASecondRun(Runnable ran, Runnable waitUntilRun) throws InterruptedException, ExecutionException {
        FutureTask<Integer> own = new FutureTask<>(() -> 1);
        own.run();
        new Thread(() -> {
            ++box.value;
            own.run();
            ran.run();
        }).start();
        waitUntilRun.run();
        own.get();
        return ++box.value;
    }

    /** Hands work to {@code given} and updates once {@code awaited}, another name of the same pool, has ended. */
    public int updateOnceTheOtherNameEnded(ExecutorService given, ExecutorService awaited, boolean polls) throws InterruptedException {
        given.execute(() -> ++box.value);
        awaited.shutdown();
        if (!polls) {
            return awaited.awaitTermination(10, TimeUnit.SECONDS) ? ++box.value : -1;
        }
        while (!awaited.isTerminated()) {
            Thread.onSpinWait();
        }
        return ++box.value;
    }

    /** What a pool of the caller's own wants each task to be. */
    public interface Named {
    }

    /** Hands named work over in every way that lets the executor make its own future of it, and adds the answers up. */
    public int sumOfNamedWork(ExecutorService pool) throws Exception {
        Callable<Integer> work = (Callable<Integer> & Named) () -> 1;
        return pool.invokeAll(List.of(work)).get(0).get() + pool.invokeAll(List.of(work), 10, TimeUnit.SECONDS).get(0).get()
                + pool.invokeAny(List.of(work)) + pool.invokeAny(List.of(work), 10, TimeUnit.SECONDS)
                + pool.submit(work).get();
    }

    /** Hands each piece of work its own box and updates that once the submitter has got the answer itself. */
    public int updateEachOnceAnswered(ExecutorService pool, int pieces) throws Exception {
        CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
        Box[] boxes = new Box[pieces];
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < pieces; i++) {
            Box own = new Box();
            boxes[i] = own;
            futures.add(service.submit(() -> ++own.value));
        }
        for (int i = 0; i < pieces; i++) {
            futures.get(i).get();
            ++boxes[i].value;
        }
        return 1;
    }

    /** Hands work over whose answer another thread takes. */
    public void answerForAnother(ExecutorService pool, Callable<Object> work) throws InterruptedException {
        CompletionService<Object> service = new ExecutorCompletionService<>(pool);
        service.submit(work);
        Thread consumer = new Thread(() -> {
            try {
                service.take().get();
            } catch (InterruptedException | ExecutionException e) {
                throw new IllegalStateException(e);
            }
        });
        consumer.start();
        consumer.join();
    }

    /** Hands over several pieces of work and wants only the first answer. */
    public void answerForTheFirst(Executor pool, List<? extends Callable<Object>> work)
            throws InterruptedException, ExecutionException {
        CompletionService<Object> service = new ExecutorCompletionService<>(pool);
        for (Callable<Object> piece : work) {
            service.submit(piece);
        }
        service.take().get();
    }

    /** A task of {@code pool} gives it another through a completion service, and waits for that one a little. */
    public String waitForAPieceOnItsOwnPool(ExecutorService pool) throws InterruptedException, ExecutionException {
        return pool.submit(() -> {
            Future<String> piece = new ExecutorCompletionService<String>(pool).submit(() -> "done");
            try {
                return piece.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException late) {
                return "timed out";
            }
        }).get();
    }

    /** How a caller gets a future back from a completion service, or out of the queue it gave that. */
    public enum Taking {
        TAKE, POLL, POLL_TIMED, TAKE_FROM_ITS_QUEUE, POLL_ITS_QUEUE, POLL_ITS_QUEUE_TIMED, DRAIN_ITS_QUEUE, DRAIN_ITS_QUEUE_INTO_A_SET,
        PEEK_AT_ITS_QUEUE, ITERATE_ITS_QUEUE, FOR_EACH_OF_ITS_QUEUE, STREAM_ITS_QUEUE, REMOVE_IF_FROM_ITS_QUEUE, COPY_ITS_QUEUE
    }

    /** Updates once the future of some work came out of its completion service, without asking for its value. */
    public int updateOnceTaken(ScheduledExecutorService pool, Taking how) throws InterruptedException {
        BlockingQueue<Future<Integer>> completed = new LinkedBlockingQueue<>();
        CompletionService<Integer> service = new ExecutorCompletionService<>(pool, completed);
        Future<Integer> submitted = service.submit(() -> ++box.value);
        Future<Integer> taken = null;
        while (taken == null) {
            taken = switch (how) {
                case TAKE -> service.take();
                case POLL -> service.poll();
                case POLL_TIMED -> service.poll(1, TimeUnit.SECONDS);
                case TAKE_FROM_ITS_QUEUE -> completed.take();
                case POLL_ITS_QUEUE -> completed.poll();
                case POLL_ITS_QUEUE_TIMED -> completed.poll(1, TimeUnit.SECONDS);
                case DRAIN_ITS_QUEUE -> {
                    List<Future<Integer>> all = new ArrayList<>();
                    yield completed.drainTo(all) == 0 ? null : all.get(0);
                }
                case DRAIN_ITS_QUEUE_INTO_A_SET -> {
                    Set<Future<Integer>> all = new HashSet<>();
                    yield completed.drainTo(all) == 0 ? null : all.iterator().next();
                }
                case PEEK_AT_ITS_QUEUE -> completed.peek();
                case ITERATE_ITS_QUEUE -> {
                    Future<Integer> last = null;
                    for (Future<Integer> each : completed) {
                        last = each;
                    }
                    yield last;
                }
                case FOR_EACH_OF_ITS_QUEUE -> {
                    List<Future<Integer>> all = new ArrayList<>();
                    completed.forEach(all::add);
                    yield all.isEmpty() ? null : submitted;
                }
                case STREAM_ITS_QUEUE -> completed.stream().toList().isEmpty() ? null : submitted;
                case REMOVE_IF_FROM_ITS_QUEUE -> completed.removeIf(each -> true) ? submitted : null;
                case COPY_ITS_QUEUE -> completed.toArray().length == 0 ? null : submitted;
            };
        }
        return ++box.value;
    }

    /** Updates once the future of some work, put into a queue before that ended, came out of it and happens to be done. */
    public int updateOnceTakenFromAQueueOfItsOwn(ExecutorService pool, Consumer<Future<?>> waitUntilDone) throws InterruptedException {
        BlockingQueue<Future<Integer>> handedOver = new LinkedBlockingQueue<>();
        handedOver.add(pool.submit(() -> ++box.value));
        waitUntilDone.accept(handedOver.peek());
        handedOver.take();
        return ++box.value;
    }

    /** What a program puts into the queue of a completion service itself. */
    public enum ByHand { A_POOLS_FUTURE, A_COMPLETABLE_FUTURE }

    /** Updates once a future it put into a completion service's queue itself came out of it and happens to be done. */
    public int updateOnceTakenAsItWasPutThere(ExecutorService pool, ByHand what, Consumer<Future<?>> waitUntilDone)
            throws InterruptedException {
        BlockingQueue<Future<Integer>> completed = new LinkedBlockingQueue<>();
        CompletionService<Integer> service = new ExecutorCompletionService<>(pool, completed);
        service.submit(() -> 1);
        completed.take();
        Future<Integer> own;
        if (what == ByHand.A_POOLS_FUTURE) {
            own = pool.submit(() -> ++box.value);
            completed.add(own);
        } else { // by a thread of its own, so that this one does not know whose work it is
            Thread maker = new Thread(() -> completed.add(CompletableFuture.supplyAsync(() -> ++box.value, pool)));
            maker.start();
            maker.join();
            own = completed.peek();
        }
        waitUntilDone.accept(own);
        waitUntilDone.accept(service.submit(() -> 2));
        return completed.take() == own ? ++box.value : -1;
    }

    /** Updates after a poll that found nothing, since the work had written and still ran. */
    public int updateAfterAnEmptyPoll(ScheduledExecutorService pool, Runnable wrote, Runnable waitUntilWritten,
                                      Runnable waitUntilUpdated, Runnable updated) {
        CompletionService<Integer> service = new ExecutorCompletionService<>(pool);
        service.submit(() -> {
            int made = ++box.value;
            wrote.run();
            waitUntilUpdated.run();
            return made;
        });
        waitUntilWritten.run();
        boolean nothing = service.poll() == null;
        int made = ++box.value;
        updated.run();
        return nothing ? made : -1;
    }

    /** Another thread takes the future, updates, and says so, before the submit that made it has returned. */
    public int updateBeforeTheSubmitReturns(Executor startsAndWaits, Runnable taken) throws InterruptedException {
        CompletionService<Integer> service = new ExecutorCompletionService<>(startsAndWaits);
        Thread taker = new Thread(() -> {
            try {
                service.take();
                ++box.value;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                taken.run();
            }
        });
        taker.start();
        service.submit(() -> ++box.value);
        taker.join();
        return ++box.value;
    }

    /**
     * A timed {@code invokeAll} gives up on work that ignores the interrupt, writes later and says when it did. Work
     * that had not begun by then never runs, so it is handed over again, for longer.
     */
    public int updateAfterGivingUp(ScheduledExecutorService pool, AtomicBoolean begun, Runnable gaveUp,
                                   Runnable waitUntilGivenUp, Runnable wrote, Runnable waitUntilWritten)
            throws InterruptedException {
        List<Future<Integer>> futures;
        long millis = 25;
        do {
            millis *= 2;
            futures = pool.invokeAll(List.of(() -> {
                begun.setPlain(true); // which orders nobody
                waitUntilGivenUp.run();
                box.value = 7;
                wrote.run();
                return 7;
            }), millis, TimeUnit.MILLISECONDS);
        } while (!begun.getPlain());
        gaveUp.run();
        waitUntilWritten.run();
        int updated = ++box.value;
        return futures.get(0).isCancelled() ? updated : -1;
    }

    /**
     * {@code invokeAny} returns what the first piece of work made while the second runs on, and writes later.
     * {@code meet} returns once both run.
     */
    public int updateBesideTheLoser(ScheduledExecutorService pool, Runnable meet, Runnable won, Runnable waitUntilWon,
                                    Runnable wrote, Runnable waitUntilWritten) throws Exception {
        String winner = pool.invokeAny(List.of(() -> {
            meet.run();
            return "won";
        }, () -> {
            meet.run();
            waitUntilWon.run();
            box.value = 7;
            wrote.run();
            return "lost";
        }));
        won.run();
        waitUntilWritten.run();
        int updated = ++box.value;
        return "won".equals(winner) ? updated : -1;
    }
}
