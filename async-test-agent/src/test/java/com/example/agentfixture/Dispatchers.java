package com.example.agentfixture;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Dispatcher threads that take an interrupt as their stop signal, as MBassador's do (#1964).
 *
 * <p>Each loop is its own method, so a finding names which one stopped. {@link #ownTask} runs a
 * task that sets the thread's interrupt flag, and its loop ends on the next {@code take} with a
 * task still queued. {@link #shutDown} runs only quiet tasks and is stopped from outside, which is
 * what the loop's catch is for. {@link #clearing} runs the same flag-setting task but clears the
 * flag after each task unless it is stopping, the fix, and is then stopped from outside.
 */
public final class Dispatchers {

    private Dispatchers() {
    }

    /** Sets this thread's interrupt flag, as a task that restores one would. */
    static void interruptThisThread() {
        Thread.currentThread().interrupt();
    }

    /**
     * {@return how many of the two queued tasks ran} A task sets the flag; the dispatcher ends on
     * the next take without running the second.
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTask() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        tasks.add(Dispatchers::interruptThisThread);
        tasks.add(() -> ran[0]++);
        Thread dispatcher = new Thread(() -> stopsOnItsOwnTask(tasks), "dispatcher-own-task");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnItsOwnTask(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return whether the dispatcher stopped} It runs one quiet task, then waits on an empty
     * queue until it is interrupted from here.
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDown() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(() -> { });
        Thread dispatcher = new Thread(() -> stopsWhenShutDown(tasks), "dispatcher-shut-down");
        dispatcher.setDaemon(true);
        dispatcher.start();
        while (!tasks.isEmpty()) {
            Thread.onSpinWait();
        }
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void stopsWhenShutDown(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran before it was stopped, -1 if it did not stop}
     * The first sets the flag and the dispatcher clears it, so both run; once it waits on the empty
     * queue it is interrupted from here, so the interrupt cannot land before its clear.
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int clearing() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger ran = new AtomicInteger();
        tasks.add(() -> {
            interruptThisThread();
            ran.incrementAndGet();
        });
        tasks.add(ran::incrementAndGet);
        Thread dispatcher = new Thread(() -> clearsAfterEachTask(tasks), "dispatcher-clearing");
        dispatcher.setDaemon(true);
        dispatcher.start();
        awaitWaiting(dispatcher, () -> ran.get() == 2);
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return dispatcher.isAlive() ? -1 : ran.get();
    }

    private static void clearsAfterEachTask(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
                Thread.interrupted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran before it was stopped, -1 if it did not stop}
     * The first task sets the flag and then hands it to {@code clear}, code the agent does not weave,
     * which clears it; once the dispatcher waits on the empty queue it is interrupted from here
     * (#2117). The stop came from outside.
     *
     * @param clear clears the calling thread's flag, from a class the agent leaves alone
     * @throws InterruptedException when the join is interrupted
     */
    public static int clearedElsewhere(Runnable clear) throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger ran = new AtomicInteger();
        tasks.add(() -> {
            interruptThisThread();
            clear.run();
            ran.incrementAndGet();
        });
        tasks.add(ran::incrementAndGet);
        Thread dispatcher = new Thread(() -> stopsAfterAClearElsewhere(tasks), "dispatcher-cleared-elsewhere");
        dispatcher.setDaemon(true);
        dispatcher.start();
        awaitWaiting(dispatcher, () -> ran.get() == 2);
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return dispatcher.isAlive() ? -1 : ran.get();
    }

    private static void stopsAfterAClearElsewhere(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Waits until {@code ready} holds and {@code thread} is parked, up to 10 seconds.
     *
     * @throws InterruptedException when interrupted while waiting
     */
    private static void awaitWaiting(Thread thread, java.util.function.BooleanSupplier ready)
            throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline && !(ready.getAsBoolean()
                && (thread.getState() == Thread.State.WAITING || thread.getState() == Thread.State.TIMED_WAITING))) {
            Thread.sleep(1);
        }
    }

    /**
     * {@return whether the dispatcher stopped} A task's helper sleeps; the shutdown interrupts it
     * there. The helper restores the flag and throws a wrapper, and the task restores it again on
     * the wrapper: the flag is the shutdown's, restored twice (#1964 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean restoredTwice() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger started = new AtomicInteger();
        tasks.add(() -> {
            started.incrementAndGet();
            try {
                sleepOrWrap();
            } catch (IllegalStateException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread dispatcher = new Thread(() -> stopsAfterARestoredShutdown(tasks), "dispatcher-restored-twice");
        dispatcher.setDaemon(true);
        dispatcher.start();
        awaitWaiting(dispatcher, () -> started.get() == 1);
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void sleepOrWrap() {
        try {
            Thread.sleep(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void stopsAfterARestoredShutdown(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return whether the dispatcher stopped} A task saves the flag with
     * {@code Thread.interrupted()} and restores it when done; the shutdown interrupts it while it
     * runs, so the restored flag is the shutdown's (#1964 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean savedAndRestored() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger state = new AtomicInteger();
        tasks.add(() -> {
            state.set(1);
            while (state.get() == 1) {
                Thread.onSpinWait();                     // busy, not waiting: the interrupt stays pending
            }
            boolean was = Thread.interrupted();
            try {
                state.incrementAndGet();
            } finally {
                if (was) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        Thread dispatcher = new Thread(() -> stopsAfterASavedFlag(tasks), "dispatcher-saved-flag");
        dispatcher.setDaemon(true);
        dispatcher.start();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (state.get() != 1 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        dispatcher.interrupt();
        state.set(2);
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void stopsAfterASavedFlag(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTask}, with the take under a lock
     * released in a finally: the interrupt the take throws passes through the finally, whose
     * {@code unlock()} is a call the loop's catch protects (#2117 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskUnderALock() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        tasks.add(Dispatchers::interruptThisThread);
        tasks.add(() -> ran[0]++);
        Thread dispatcher = new Thread(() -> stopsUnderALock(tasks), "dispatcher-under-a-lock");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsUnderALock(BlockingQueue<Runnable> tasks) {
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        while (true) {
            try {
                lock.lock();
                try {
                    tasks.take().run();
                } finally {
                    lock.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** A resource whose close does nothing, so javac's try-with-resources catches and rethrows. */
    static final class Resource implements AutoCloseable {
        @Override
        public void close() {
            // nothing to release
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTask}, with the take inside a
     * try-with-resources, whose generated catch takes the interrupt and rethrows it before the
     * loop's catch does (#1964 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskInTryWithResources() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        tasks.add(Dispatchers::interruptThisThread);
        tasks.add(() -> ran[0]++);
        Thread dispatcher = new Thread(() -> stopsInATryWithResources(tasks), "dispatcher-try-with-resources");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsInATryWithResources(BlockingQueue<Runnable> tasks) {
        while (true) {
            try (Resource resource = new Resource()) {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTask}, with the flag set through
     * a method reference the dispatcher binds to itself, {@code self::interrupt}, an
     * {@code invokedynamic} rather than a call (#2118).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughAMethodReference() throws InterruptedException {
        // A LinkedBlockingQueue: its take checks the flag on every JDK, where a LinkedBlockingDeque's
        // takes a queued task without looking before JDK 26.
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        Thread dispatcher = new Thread(() -> stopsOnAMethodReference(tasks, () -> ran[0]++),
                "dispatcher-method-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnAMethodReference(BlockingQueue<Runnable> tasks, Runnable second) {
        Thread self = Thread.currentThread();
        tasks.add(self::interrupt);
        tasks.add(second);
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return whether the dispatcher stopped} As {@link #shutDown}, with the interrupt from outside
     * sent through a method reference bound to the dispatcher, {@code dispatcher::interrupt}, run on
     * this thread: the stop signal, not the dispatcher's own flag (#2118).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughAMethodReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(() -> { });
        Thread dispatcher = new Thread(() -> stopsWhenShutDownByAReference(tasks), "dispatcher-shut-down-by-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        awaitWaiting(dispatcher, tasks::isEmpty);
        Runnable stop = dispatcher::interrupt;
        stop.run();
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void stopsWhenShutDownByAReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughAMethodReference},
     * with the flag set through an unbound {@code Thread::interrupt} the dispatcher's own task
     * applies to the dispatcher (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughAnUnboundReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        Thread dispatcher = new Thread(() -> stopsOnAnUnboundReference(tasks, () -> ran[0]++),
                "dispatcher-unbound-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnAnUnboundReference(BlockingQueue<Runnable> tasks, Runnable second) {
        Consumer<Thread> stop = Thread::interrupt;
        Thread self = Thread.currentThread();
        tasks.add(() -> stop.accept(self));
        tasks.add(second);
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** A marker interface: a reference cast to it links through {@code altMetafactory} (#2146). */
    public interface Marked {
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughAMethodReference},
     * with {@code self::interrupt} cast to a marker interface as well, which javac links through
     * {@code LambdaMetafactory.altMetafactory} (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughAMarkedReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        Thread dispatcher = new Thread(() -> stopsOnAMarkedReference(tasks, () -> ran[0]++),
                "dispatcher-marked-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnAMarkedReference(BlockingQueue<Runnable> tasks, Runnable second) {
        Thread self = Thread.currentThread();
        tasks.add((Runnable & Marked) self::interrupt);
        tasks.add(second);
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughAnUnboundReference},
     * with the unbound {@code Thread::interrupt} cast to a marker interface as well (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughAMarkedUnboundReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        Thread dispatcher = new Thread(() -> stopsOnAMarkedUnboundReference(tasks, () -> ran[0]++),
                "dispatcher-marked-unbound-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnAMarkedUnboundReference(BlockingQueue<Runnable> tasks, Runnable second) {
        Consumer<Thread> stop = (Consumer<Thread> & Marked) Thread::interrupt;
        Thread self = Thread.currentThread();
        tasks.add(() -> stop.accept(self));
        tasks.add(second);
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return whether the dispatcher stopped} As {@link #shutDownThroughAMethodReference}, with
     * {@code dispatcher::interrupt} cast to a marker interface as well: still the stop signal (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughAMarkedReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(() -> { });
        Thread dispatcher = new Thread(() -> stopsWhenShutDownByAMarkedReference(tasks),
                "dispatcher-shut-down-by-marked-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        awaitWaiting(dispatcher, tasks::isEmpty);
        Runnable stop = (Runnable & Marked) dispatcher::interrupt;
        stop.run();
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void stopsWhenShutDownByAMarkedReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return whether a serializable {@code Thread::interrupt}, written out and read back,
     * interrupts the thread it is applied to} The weaver leaves a serializable reference alone
     * (#2146): the class's {@code $deserializeLambda$} checks the target a deserialized reference
     * names, and a reference retargeted to a hook would no longer read back.
     *
     * @throws IOException when the round trip fails
     * @throws ClassNotFoundException when the round trip fails
     * @throws InterruptedException when the join is interrupted
     */
    @SuppressWarnings("unchecked")
    public static boolean serializableReferenceRoundTrips()
            throws IOException, ClassNotFoundException, InterruptedException {
        Consumer<Thread> stop = (Consumer<Thread> & Serializable) Thread::interrupt;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(stop);
        }
        Consumer<Thread> read;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            read = (Consumer<Thread>) in.readObject();
        }
        boolean[] woken = new boolean[1];
        Thread sleeper = new Thread(() -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                woken[0] = true;
            }
        }, "serializable-reference-sleeper");
        sleeper.setDaemon(true);
        sleeper.start();
        read.accept(sleeper);
        sleeper.join(10_000);
        return woken[0];
    }

    /**
     * {@return whether the dispatcher stopped} As {@link #shutDownThroughAMethodReference}, with an
     * unbound {@code Thread::interrupt} applied to the dispatcher on this thread: the stop signal
     * (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughAnUnboundReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(() -> { });
        Thread dispatcher = new Thread(() -> stopsWhenShutDownByAnUnboundReference(tasks),
                "dispatcher-shut-down-by-unbound-reference");
        dispatcher.setDaemon(true);
        dispatcher.start();
        awaitWaiting(dispatcher, tasks::isEmpty);
        Consumer<Thread> stop = Thread::interrupt;
        stop.accept(dispatcher);
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void stopsWhenShutDownByAnUnboundReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTask}, with a dispatcher thread
     * whose own task is {@code super::interrupt}, which javac compiles to a synthetic method's
     * {@code invokespecial} (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughASuperReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        SuperDispatcher dispatcher = new SuperDispatcher(tasks, true);
        tasks.add(() -> ran[0]++);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    /**
     * {@return whether the dispatcher stopped} A dispatcher thread stopped from this thread by a
     * {@code shutdown()} of its own that calls {@code super.interrupt()}: the stop signal (#2146).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughASuperCall() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(() -> { });
        SuperDispatcher dispatcher = new SuperDispatcher(tasks, false);
        dispatcher.start();
        awaitWaiting(dispatcher, tasks::isEmpty);
        dispatcher.shutdown();
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughASuperReference},
     * with a task that calls a method of the dispatcher doing {@code super.interrupt()} directly
     * (#2146 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughASuperCall() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        SuperDispatcher dispatcher = new SuperDispatcher(tasks, SuperDispatcher.CALLS_SUPER);
        tasks.add(() -> ran[0]++);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    /**
     * {@return how many of the two queued tasks ran} A dispatcher thread that overrides
     * {@code interrupt()} to close something first, and whose own task is a reference to that
     * override, which javac names the subclass as the owner of (#2146 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughAnOverridingReference() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        OverridingDispatcher dispatcher = new OverridingDispatcher(tasks, true);
        tasks.add(() -> ran[0]++);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    /**
     * {@return whether the dispatcher stopped} As {@link #restoredTwice}, with a dispatcher whose
     * {@code interrupt()} override ends in {@code super.interrupt()}: the shutdown from this thread
     * goes through the override, and the flag is the shutdown's (#2146 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughAnOverride() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger started = new AtomicInteger();
        tasks.add(() -> {
            started.incrementAndGet();
            try {
                sleepOrWrap();
            } catch (IllegalStateException e) {
                Thread.currentThread().interrupt();
            }
        });
        OverridingDispatcher dispatcher = new OverridingDispatcher(tasks, false);
        dispatcher.start();
        awaitWaiting(dispatcher, () -> started.get() == 1);
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return !dispatcher.isAlive() && dispatcher.closed;
    }

    /**
     * {@return whether the dispatcher stopped} As {@link #shutDownThroughAMethodReference}, with a
     * dispatcher whose {@code interrupt()} is an override, so the reference names it (#2146 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughAReferenceToAnOverride() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger started = new AtomicInteger();
        // The task restores the flag, which dispatches to the override, and the loop then catches it:
        // a second hook on the override's super.interrupt() would be read there as an own set.
        tasks.add(() -> {
            started.incrementAndGet();
            try {
                sleepOrWrap();
            } catch (IllegalStateException e) {
                Thread.currentThread().interrupt();
            }
        });
        OverridingDispatcher dispatcher = new OverridingDispatcher(tasks, OverridingDispatcher.STOPPED_BY_A_REFERENCE);
        dispatcher.start();
        awaitWaiting(dispatcher, () -> started.get() == 1);
        Runnable stop = dispatcher::interrupt;
        stop.run();
        dispatcher.join(10_000);
        return !dispatcher.isAlive() && dispatcher.closed;
    }

    private static void stopsWhenShutDownByAReferenceToAnOverride(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsOnAnOverridingReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenShutDownThroughAnOverride(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsOnASuperCall(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** A dispatcher thread whose {@code interrupt()} closes something before it interrupts (#2146 review). */
    static final class OverridingDispatcher extends Thread {
        /** Stopped from another thread through {@code dispatcher::interrupt}. */
        static final int STOPPED_BY_A_REFERENCE = 2;

        private final BlockingQueue<Runnable> tasks;
        private final int mode;
        volatile boolean closed;

        OverridingDispatcher(BlockingQueue<Runnable> tasks, boolean stopsItself) {
            this(tasks, stopsItself ? 1 : 0);
        }

        OverridingDispatcher(BlockingQueue<Runnable> tasks, int mode) {
            super(mode == 1 ? "dispatcher-overriding-reference"
                    : mode == STOPPED_BY_A_REFERENCE ? "dispatcher-shut-down-by-a-reference-to-an-override"
                    : "dispatcher-shut-down-through-override");
            setDaemon(true);
            this.tasks = tasks;
            this.mode = mode;
            if (mode == 1) {
                tasks.add(this::interrupt);
            }
        }

        @Override
        public void interrupt() {
            try {
                closed = true;
            } finally {
                super.interrupt();
            }
        }

        @Override
        public void run() {
            if (mode == 1) {
                stopsOnAnOverridingReference(tasks);
            } else if (mode == STOPPED_BY_A_REFERENCE) {
                stopsWhenShutDownByAReferenceToAnOverride(tasks);
            } else {
                stopsWhenShutDownThroughAnOverride(tasks);
            }
        }
    }

    /**
     * A dispatcher thread whose {@code interrupt()} override reaches {@code super.interrupt()} one
     * hop away, through a private helper or a lambda, where the weaver's skip by method name does
     * not reach (#2150).
     */
    static final class IndirectOverridingDispatcher extends Thread {
        /** Shut down from another thread; the override calls a helper. */
        static final int HELPER = 0;
        /** Shut down from another thread; the override runs a lambda. */
        static final int LAMBDA = 1;
        /** Stops itself through its own task {@code this::interrupt}; the override calls a helper. */
        static final int HELPER_OWN = 2;
        /** Stops itself through its own task {@code this::interrupt}; the override runs a lambda. */
        static final int LAMBDA_OWN = 3;
        /** Shut down from another thread; the override runs {@code super::interrupt}. */
        static final int SUPER_REFERENCE = 4;

        private final BlockingQueue<Runnable> tasks;
        private final int mode;
        volatile boolean closed;

        IndirectOverridingDispatcher(BlockingQueue<Runnable> tasks, int mode) {
            super(mode == HELPER ? "dispatcher-helper-override" : mode == LAMBDA ? "dispatcher-lambda-override"
                    : mode == HELPER_OWN ? "dispatcher-helper-override-own"
                    : mode == LAMBDA_OWN ? "dispatcher-lambda-override-own" : "dispatcher-super-reference-override");
            setDaemon(true);
            this.tasks = tasks;
            this.mode = mode;
            if (mode == HELPER_OWN || mode == LAMBDA_OWN) {
                tasks.add(this::interrupt);
            }
        }

        @Override
        public void interrupt() {
            closed = true;
            if (mode == LAMBDA || mode == LAMBDA_OWN) {
                Runnable stop = () -> super.interrupt();
                stop.run();
            } else if (mode == SUPER_REFERENCE) {
                Runnable stop = super::interrupt;
                stop.run();
            } else {
                closeAndInterrupt();
            }
        }

        private void closeAndInterrupt() {
            super.interrupt();
        }

        @Override
        public void run() {
            if (mode == HELPER) {
                stopsWhenShutDownThroughAHelperOverride(tasks);
            } else if (mode == LAMBDA) {
                stopsWhenShutDownThroughALambdaOverride(tasks);
            } else if (mode == HELPER_OWN) {
                stopsOnAHelperOverridingReference(tasks);
            } else if (mode == LAMBDA_OWN) {
                stopsOnALambdaOverridingReference(tasks);
            } else {
                stopsWhenShutDownThroughASuperReferenceOverride(tasks);
            }
        }
    }

    /**
     * {@return whether the dispatcher stopped and closed} As {@link #shutDownThroughAnOverride},
     * with an override that reaches {@code super.interrupt()} through a helper or a lambda (#2150).
     *
     * @param mode {@code IndirectOverridingDispatcher.HELPER}, {@code LAMBDA} or {@code SUPER_REFERENCE}
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDownThroughAnIndirectOverride(int mode) throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger started = new AtomicInteger();
        tasks.add(() -> {
            started.incrementAndGet();
            try {
                sleepOrWrap();
            } catch (IllegalStateException e) {
                Thread.currentThread().interrupt();
            }
        });
        IndirectOverridingDispatcher dispatcher = new IndirectOverridingDispatcher(tasks, mode);
        dispatcher.start();
        awaitWaiting(dispatcher, () -> started.get() == 1);
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return !dispatcher.isAlive() && dispatcher.closed;
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughAnOverridingReference},
     * with an override that reaches {@code super.interrupt()} through a helper (#2150).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughAHelperOverride() throws InterruptedException {
        return ownTaskThroughAnIndirectOverride(IndirectOverridingDispatcher.HELPER_OWN);
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughAHelperOverride}, with
     * the override's {@code super.interrupt()} in a lambda (#2150 review).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughALambdaOverride() throws InterruptedException {
        return ownTaskThroughAnIndirectOverride(IndirectOverridingDispatcher.LAMBDA_OWN);
    }

    private static int ownTaskThroughAnIndirectOverride(int mode) throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        IndirectOverridingDispatcher dispatcher = new IndirectOverridingDispatcher(tasks, mode);
        tasks.add(() -> ran[0]++);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    /**
     * A thread whose {@code interrupt()} override interrupts the workers it supervises before
     * itself, directly or through {@code Thread::interrupt}: a worker that calls it interrupts
     * itself from inside another thread's override (#2150 review).
     */
    static final class Supervisor extends Thread {
        private final List<Thread> workers;
        private final boolean throughAReference;

        Supervisor(List<Thread> workers, boolean throughAReference) {
            super("supervisor");
            this.workers = workers;
            this.throughAReference = throughAReference;
        }

        @Override
        public void interrupt() {
            if (throughAReference) {
                workers.forEach(Thread::interrupt);
            } else {
                for (Thread worker : workers) {
                    worker.interrupt();
                }
            }
            super.interrupt();
        }
    }

    private static int ownTaskOfAnOverridingWorkerThroughASupervisor() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        List<Thread> workers = new java.util.concurrent.CopyOnWriteArrayList<>();
        Supervisor supervisor = new Supervisor(workers, false);
        Thread worker = new OverridingWorker(tasks);
        workers.add(worker);
        tasks.add(() -> supervisor.interrupt());
        tasks.add(() -> ran[0]++);
        worker.start();
        worker.join(10_000);
        return ran[0];
    }

    /**
     * A worker whose own class overrides {@code interrupt()}, so a check of its stack is not skipped:
     * the supervisor's override frame on it is another class's, which the worker is no instance of.
     */
    static final class OverridingWorker extends Thread {
        private final BlockingQueue<Runnable> tasks;
        volatile boolean closed;

        OverridingWorker(BlockingQueue<Runnable> tasks) {
            super("dispatcher-supervised-overriding");
            setDaemon(true);
            this.tasks = tasks;
        }

        @Override
        public void interrupt() {
            closed = true;
            super.interrupt();
        }

        @Override
        public void run() {
            stopsWhenItsSupervisorInterruptsAnOverridingWorker(tasks);
        }
    }

    private static void stopsWhenItsSupervisorInterruptsAnOverridingWorker(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran} As {@link #ownTaskThroughASupervisor}, with a
     * worker whose own class overrides {@code interrupt()} (#2150 review 2).
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughASupervisorOfAnOverridingWorker() throws InterruptedException {
        return ownTaskOfAnOverridingWorkerThroughASupervisor();
    }

    /**
     * {@return how many of the two queued tasks ran} A plain dispatcher's own task interrupts its
     * supervisor, whose override interrupts the dispatcher among its workers: the dispatcher's flag
     * is its own task's, though another thread's {@code interrupt()} override is on its stack.
     *
     * @param throughAReference whether the override interrupts its workers through {@code Thread::interrupt}
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTaskThroughASupervisor(boolean throughAReference) throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        List<Thread> workers = new java.util.concurrent.CopyOnWriteArrayList<>();
        Supervisor supervisor = new Supervisor(workers, throughAReference);
        Thread dispatcher = new Thread(throughAReference
                ? () -> stopsWhenItsSupervisorInterruptsThroughAReference(tasks)
                : () -> stopsWhenItsSupervisorInterruptsIt(tasks), "dispatcher-supervised");
        dispatcher.setDaemon(true);
        workers.add(dispatcher);
        tasks.add(() -> supervisor.interrupt());
        tasks.add(() -> ran[0]++);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnALambdaOverridingReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenShutDownThroughASuperReferenceOverride(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenItsSupervisorInterruptsIt(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenItsSupervisorInterruptsThroughAReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenShutDownThroughAHelperOverride(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenShutDownThroughALambdaOverride(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsOnAHelperOverridingReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsOnASuperReference(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void stopsWhenShutDownBySuper(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** A dispatcher thread that stops through its superclass's {@code interrupt()} (#2146). */
    static final class SuperDispatcher extends Thread {
        /** Its own task is a direct call of a method doing {@code super.interrupt()}. */
        static final int CALLS_SUPER = 2;

        private final BlockingQueue<Runnable> tasks;
        private final int mode;

        SuperDispatcher(BlockingQueue<Runnable> tasks, boolean stopsItself) {
            this(tasks, stopsItself ? 1 : 0);
        }

        SuperDispatcher(BlockingQueue<Runnable> tasks, int mode) {
            super(mode == 1 ? "dispatcher-super-reference"
                    : mode == CALLS_SUPER ? "dispatcher-super-call" : "dispatcher-shut-down-by-super");
            setDaemon(true);
            this.tasks = tasks;
            this.mode = mode;
            if (mode == 1) {
                tasks.add(super::interrupt);
            } else if (mode == CALLS_SUPER) {
                tasks.add(this::shutdown);
            }
        }

        void shutdown() {
            super.interrupt();
        }

        @Override
        public void run() {
            if (mode == 1) {
                stopsOnASuperReference(tasks);
            } else if (mode == CALLS_SUPER) {
                stopsOnASuperCall(tasks);
            } else {
                stopsWhenShutDownBySuper(tasks);
            }
        }
    }
}
