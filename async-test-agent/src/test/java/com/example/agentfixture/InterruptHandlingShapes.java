package com.example.agentfixture;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

/**
 * One method per way of handling {@link InterruptedException}, for the handler weaver to judge.
 *
 * <p>The swallowing shapes neither rethrow nor restore the flag and go on, or return to a caller
 * that never learns of the interrupt. The handled shapes rethrow, wrap and throw, restore the flag
 * directly or through a helper. Every method runs without an interrupt arriving: the judgement is
 * of the handler's code, not of a handler that ran.
 */
public class InterruptHandlingShapes {

    private static final Logger LOG = Logger.getLogger(InterruptHandlingShapes.class.getName());

    private final BlockingQueue<String> queue = new LinkedBlockingQueue<>();

    /** Counts the handled-shape calls, so a test can see they ran. */
    public int calls;

    /** Swallows: an empty handler, and execution goes on. */
    public void swallowEmpty() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            // nothing
        }
        calls++;
    }

    /** Swallows: logs and goes on. */
    public void swallowLogged() {
        try {
            queue.poll(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            LOG.warning("interrupted: " + e);
        }
        calls++;
    }

    /**
     * Swallows: returns a default to a caller that never learns the thread was interrupted.
     *
     * @return the polled element, or {@code "none"}
     */
    public String swallowByReturning() {
        try {
            String polled = queue.poll(1, TimeUnit.MILLISECONDS);
            return polled == null ? "none" : polled;
        } catch (InterruptedException e) {
            return "none";
        }
    }

    /** Swallows in a multi-catch that also names another exception. */
    public void swallowInAMultiCatch() {
        try {
            sleepOrTimeOut();
        } catch (InterruptedException | TimeoutException e) {
            LOG.fine("gave up");
        }
        calls++;
    }

    private static void sleepOrTimeOut() throws InterruptedException, TimeoutException {
        Thread.sleep(0);
    }

    /**
     * Swallows on one path: the flag is restored only when {@code calls} is negative, which it
     * never is, and the other path returns with the interrupt lost (#996).
     */
    public void restoreOnOnePathOnly() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            if (calls < 0) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Swallows: the only call in the handler names an interrupt, {@code acquireUninterruptibly},
     * and sets no flag (#996).
     */
    public void callAnUninterruptibleMethod() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            PERMITS.acquireUninterruptibly();
            PERMITS.release();
        }
    }

    private static final java.util.concurrent.Semaphore PERMITS = new java.util.concurrent.Semaphore(1);

    /** Handled: restores the flag. */
    public void restoreTheFlag() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        calls++;
    }

    /** Handled: restores the flag through a helper whose name says so. */
    public void restoreThroughAHelper() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            restoreInterrupt();
        }
        calls++;
    }

    private static void restoreInterrupt() {
        Thread.currentThread().interrupt();
    }

    /** Handled: wraps and throws. */
    public void wrapAndThrow() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        calls++;
    }

    /**
     * Handled: rethrows the exception itself.
     *
     * @throws InterruptedException when interrupted
     */
    public void rethrow() throws InterruptedException {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            LOG.fine("interrupted, passing it on");
            throw e;
        }
        calls++;
    }

    /**
     * Handled: Guava's uninterruptible idiom. The handler notes the interrupt and the loop goes on
     * waiting; the flag is restored in {@code finally} once the wait is over.
     */
    public void restoreLaterInFinally() {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    Thread.sleep(0);
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        calls++;
    }

    private final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(10);

    /**
     * Restores the flag and goes round the loop, back into the call that threw: with the flag set
     * every later {@code acquire} throws at once, so the loop returns fewer than it was asked for as
     * if it had finished (#2009, ShardingSphere's {@code ExecutorEngine.getGroupResults}).
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int restoreAndRetryInALoop() {
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return got;
    }

    /**
     * Handled: restores the flag and sets a local the loop condition reads, so the loop ends there
     * (#2009 review).
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int restoreAndSetALocalStop() {
        int got = 0;
        boolean done = false;
        while (!done) {
            try {
                permits.acquire();
                permits.release();
                got++;
                if (got == 3) {
                    done = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                done = true;
            }
        }
        return got;
    }

    /**
     * Restores the flag and retries only for an interrupt, in a catch shared with the timeouts a
     * future that never completes gives three times: a timeout restores nothing (#2009 review).
     *
     * @return how many of the 3 waits completed
     */
    public int restoreOnlyAnInterruptInAMultiCatch() {
        java.util.concurrent.CompletableFuture<Integer> never = new java.util.concurrent.CompletableFuture<>();
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                got += never.get(1, TimeUnit.MILLISECONDS);
            } catch (InterruptedException | java.util.concurrent.ExecutionException | TimeoutException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return got;
    }

    private int interruptsNoted;

    private void noteInterrupt() {
        interruptsNoted++;
    }

    /**
     * Not a restore: a call whose name mentions an interrupt and only counts it, then the loop goes
     * round (#2009 review).
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int countTheInterruptAndRetry() {
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                noteInterrupt();
            }
        }
        return got;
    }

    private final Thread peer = new Thread(() -> { });

    /**
     * Restores the flag through a stored reference to this thread and goes round the loop again
     * (#2118): the same retry as {@link #restoreAndRetryInALoop}.
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int restoreThroughAStoredSelfAndRetry() {
        Thread self = Thread.currentThread();
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                self.interrupt();
            }
        }
        return got;
    }

    /**
     * Handled, and no retry: interrupts a peer held in a local, as {@link #interruptAPeerAndRetry}
     * does through the field (#2118).
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int interruptALocalPeerAndRetry() {
        Thread other = peer;
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                other.interrupt();
            }
        }
        return got;
    }

    /**
     * Handled, and not known to retry: the local holds this thread or, on one branch, the peer
     * (#2118).
     *
     * @param toPeer whether the local is moved to the peer
     * @return how many of the 3 permits it took and gave back
     */
    public int interruptALocalSometimesAPeerAndRetry(boolean toPeer) {
        Thread target = Thread.currentThread();
        if (toPeer) {
            target = peer;
        }
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                target.interrupt();
            }
        }
        return got;
    }

    /**
     * Handled, and not known to retry: the local is this thread or the peer, chosen by a ternary,
     * so its one store is reached from two places (#2118 review).
     *
     * @param toPeer whether the local holds the peer
     * @return how many of the 3 permits it took and gave back
     */
    public int interruptATernaryLocalAndRetry(boolean toPeer) {
        Thread target = toPeer ? peer : Thread.currentThread();
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                target.interrupt();
            }
        }
        return got;
    }

    /**
     * Handled, and not known to retry: the thread interrupted is a parameter, replaced by this
     * thread only when null (#2118 review). Static, after a wide parameter, to pin the slot count.
     *
     * @param pad     a long, which takes two slots
     * @param t       the thread to interrupt, this one when null
     * @param permits the permits to take
     * @return how many of the 3 permits it took and gave back
     */
    public static int interruptAParameterAndRetry(long pad, Thread t, java.util.concurrent.Semaphore permits) {
        if (t == null) {
            t = Thread.currentThread();
        }
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                t.interrupt();
            }
        }
        return got + (int) (pad - pad);
    }

    /**
     * {@link #interruptAParameterAndRetry} as an instance method, so {@code this} takes slot 0.
     *
     * @param pad a long, which takes two slots
     * @param t   the thread to interrupt, this one when null
     * @return how many of the 3 permits it took and gave back
     */
    public int interruptAParameterOfAnInstanceAndRetry(long pad, Thread t) {
        if (t == null) {
            t = Thread.currentThread();
        }
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                t.interrupt();
            }
        }
        return got + (int) (pad - pad);
    }

    /**
     * Not a restore: interrupts another thread, not this one, then the loop goes round (#2009
     * review).
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int interruptAPeerAndRetry() {
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                peer.interrupt();
            }
        }
        return got;
    }

    /**
     * Handled: restores the flag and leaves the loop.
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int restoreAndBreakOutOfTheLoop() {
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return got;
    }

    /**
     * Handled: restores the flag and lets the loop's own check of it stop the loop, the idiom for a
     * worker loop.
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int restoreAndLetTheLoopConditionStop() {
        int got = 0;
        for (int i = 0; i < 3 && !Thread.currentThread().isInterrupted(); i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return got;
    }

    /**
     * Handled: restores the flag and throws, ending the loop.
     *
     * @return how many of the 3 permits it took and gave back
     */
    public int restoreAndThrowOutOfTheLoop() {
        int got = 0;
        for (int i = 0; i < 3; i++) {
            try {
                permits.acquire();
                permits.release();
                got++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted after " + got, e);
            }
        }
        return got;
    }

    /** Handled: a catch of something else entirely is not this rule's concern. */
    public void catchesSomethingElse() {
        try {
            Integer.parseInt("x");
        } catch (NumberFormatException e) {
            LOG.fine("not a number");
        }
        calls++;
    }

    /** Handled: restores the flag inside an outer catch of anything else, which returns (#1417). */
    public void restoreInsideAnOuterCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } catch (RuntimeException ex) {
            LOG.fine("something else went wrong");
        }
    }

    /** Swallowed: an empty handler inside an outer catch of anything else is still empty (#1417). */
    public void swallowInsideAnOuterCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                // nothing
            }
        } catch (RuntimeException ex) {
            LOG.fine("something else went wrong");
        }
    }

    /** Handled: wraps and throws inside an outer catch of an unrelated type (#1761, Artemis). */
    public void wrapInsideAnUnrelatedCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        } catch (RejectedExecutionException ex) {
            LOG.fine("rejected");
        }
    }

    /** Handled: the same, with calls that build the message first (#1761). */
    public void wrapWithAMessageInsideAnUnrelatedCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted in " + name() + calls, e);
            }
        } catch (RejectedExecutionException ex) {
            LOG.fine("rejected");
        }
    }

    private String name() {
        return getClass().getSimpleName();
    }

    /** Handled: logs, then throws the exception itself, inside an outer catch (#1761). */
    public void logAndRethrowInsideAnUnrelatedCatch() throws InterruptedException {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                LOG.fine("interrupted");
                throw e;
            }
        } catch (RejectedExecutionException ex) {
            LOG.fine("rejected");
        }
    }

    /** Handled: logs, then restores the flag, inside an outer catch (#1761). */
    public void logAndRestoreInsideAnUnrelatedCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                LOG.fine("interrupted");
                Thread.currentThread().interrupt();
            }
        } catch (RejectedExecutionException ex) {
            LOG.fine("rejected");
        }
    }

    /** Swallowed: the outer catch takes the wrapper by its exact type (#1761). */
    public void wrapCaughtByItsOwnType() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        } catch (IllegalStateException ex) {
            LOG.fine("lost");
        }
    }

    /** Swallowed: the outer catch takes the wrapper by a supertype (#1761). */
    public void wrapCaughtByASupertype() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted", e);
            }
        } catch (RuntimeException ex) {
            LOG.fine("lost");
        }
    }

    /** Swallowed: only the second outer catch takes the wrapper (#1761). */
    public void wrapCaughtByTheSecondCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        } catch (RejectedExecutionException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            LOG.fine("lost");
        }
    }

    /** Swallowed: a call before the restoring branch may fail, and the outer catch then returns (#1761). */
    public void restoreOnlyIfTheNextCallSucceeds() {
        boolean interrupted = false;
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            LOG.fine(name());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        } catch (RejectedExecutionException ex) {
            LOG.fine("rejected");
        }
    }

    /**
     * Handled: hands the exception to a helper that always throws it, a sneaky throw such as
     * SOFAJRaft's {@code ThrowUtil.throwException} (#1821).
     */
    public void rethrowThroughASneakyHelper() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            throwException(e);
        }
        calls++;
    }

    /**
     * Swallowed: Guava's {@code throwIfUnchecked} returns for a checked exception, so the
     * interrupt is lost and the method goes on (#1821).
     */
    public void swallowThroughAConditionalThrowHelper() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            throwIfUnchecked(e);
        }
        calls++;
    }

    /** Swallowed: a helper whose name mentions a Throwable but only logs it (#1821). */
    public void swallowThroughALogThrowableHelper() {
        try {
            Thread.sleep(0);
        } catch (InterruptedException e) {
            logThrowable(e);
        }
        calls++;
    }

    private static void throwException(Throwable t) {
        InterruptHandlingShapes.<RuntimeException>raise(t);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void raise(Throwable t) throws E {
        throw (E) t;
    }

    private static void throwIfUnchecked(Throwable t) {
        if (t instanceof RuntimeException unchecked) {
            throw unchecked;
        }
    }

    private static void logThrowable(Throwable t) {
        LOG.fine("failed: " + t);
    }

    /** Swallowed: only logs, inside an outer catch (#1761). */
    public void logOnlyInsideAnUnrelatedCatch() {
        try {
            try {
                Thread.sleep(0);
            } catch (InterruptedException e) {
                LOG.fine("interrupted");
            }
        } catch (RejectedExecutionException ex) {
            LOG.fine("rejected");
        }
    }

    /**
     * Handled: the handler only keeps the exception, and the code after the cleanup restores the
     * flag or rethrows it, as tomcat-jdbc's {@code FairBlockingQueue.poll} does (#1606).
     *
     * @return whether the latch opened
     * @throws InterruptedException when interrupted before the latch opened
     */
    public boolean storeThenRestoreOrRethrow() throws InterruptedException {
        InterruptedException interrupted = null;
        boolean done = false;
        try {
            done = new CountDownLatch(0).await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ix) {
            interrupted = ix;
        }
        if (interrupted != null) {
            if (done) {
                Thread.currentThread().interrupt();
            } else {
                throw interrupted;
            }
        }
        return done;
    }

    /**
     * Handled: the stored exception is thrown unless it is null, tested the other way round, which
     * javac compiles to an {@code IFNONNULL} (#1606).
     *
     * @return whether the latch opened
     * @throws InterruptedException when interrupted before the latch opened
     */
    public boolean storeThenRethrowUnlessNull() throws InterruptedException {
        InterruptedException interrupted = null;
        boolean done = false;
        try {
            done = new CountDownLatch(0).await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ix) {
            interrupted = ix;
        }
        if (interrupted == null) {
            return done;
        }
        throw interrupted;
    }

    /**
     * Swallowed: the handler keeps the exception, and the code after it only logs it (#1606).
     *
     * @return whether the latch opened
     */
    public boolean storeThenDrop() {
        InterruptedException interrupted = null;
        boolean done = false;
        try {
            done = new CountDownLatch(0).await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ix) {
            interrupted = ix;
        }
        if (interrupted != null) {
            LOG.fine("interrupted: " + interrupted);
        }
        return done;
    }

    /**
     * Handled: a retry inside the handler, with the flag restored in an outer {@code finally},
     * as RDF4J's {@code SailSourceBranch} does (#1843). Every path through the inner catch passes
     * the {@code finally} after the outer handler set the flag.
     */
    public void retryInsideTheHandlerRestoresInFinally() {
        CountDownLatch done = new CountDownLatch(0);
        boolean interrupted = false;
        while (true) {
            try {
                try {
                    done.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                    try {
                        done.await();
                        break;
                    } catch (InterruptedException again) {
                        if (done.getCount() > 0) {
                            throw new IllegalStateException(again);
                        }
                        break;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        calls++;
    }

    /**
     * Swallowed: the same retry, but the outer handler never sets the flag, so the
     * {@code finally} restores nothing (#1843).
     */
    public void retryInsideTheHandlerWithoutTheFlag() {
        CountDownLatch done = new CountDownLatch(0);
        boolean interrupted = false;
        while (true) {
            try {
                try {
                    done.await();
                    break;
                } catch (InterruptedException e) {
                    try {
                        done.await();
                        break;
                    } catch (InterruptedException again) {
                        break;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        calls++;
    }

    /**
     * Handled: the handler keeps the exception and retries; the code after it restores the flag
     * and throws the kept exception, as RDF4J's {@code AbstractSailConnection.rollback} does
     * (#1843).
     *
     * @throws InterruptedException when interrupted
     */
    public void retryInsideTheHandlerKeepsTheException() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(0);
        InterruptedException kept = null;
        try {
            done.await();
        } catch (InterruptedException e) {
            kept = e;
            try {
                done.await();
            } catch (InterruptedException again) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
        if (kept != null) {
            Thread.currentThread().interrupt();
            throw kept;
        }
        calls++;
    }

    /**
     * A dispatcher loop (#1964): it takes a task and runs it, and takes an interrupt as its stop
     * signal, restoring the flag and returning. The first task sets the flag itself, so the next
     * {@code take} throws at once and the loop ends with a task still queued, as MBassador's
     * dispatcher did.
     *
     * @return how many tasks ran before the loop stopped
     */
    public int dispatchUntilInterrupted() {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(InterruptHandlingShapes::interruptThisThread);
        tasks.add(() -> calls++);
        int ran = 0;
        while (true) {
            try {
                tasks.take().run();
                ran++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ran;
            }
        }
    }

    /**
     * The same loop, clearing a flag a task left after each task, as the fix for MBassador does
     * (#1964): both tasks run, and the loop ends when the queue is empty.
     *
     * @return how many tasks ran
     */
    public int dispatchClearingTheFlag() {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(InterruptHandlingShapes::interruptThisThread);
        tasks.add(() -> calls++);
        int ran = 0;
        while (!tasks.isEmpty()) {
            try {
                tasks.take().run();
                Thread.interrupted();
                ran++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ran;
            }
        }
        return ran;
    }

    /** Restores the flag a sleep threw for and returns, with no loop to stop (#1964). */
    public void restoreAfterASleepOutsideALoop() {
        interruptThisThread();
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        calls++;
    }

    /**
     * A loop inside the try, before the wait that throws: the catch leaves no loop around its call
     * (#1964 review).
     */
    public void waitAfterALoopInsideTheTry() {
        interruptThisThread();
        try {
            for (int i = 0; i < 3; i++) {
                calls++;
            }
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        calls++;
    }

    /** Catches the interrupt a sleep threw as an {@code Exception}, in a method with no other catch (#1964). */
    public void catchAnExceptionAroundASleep() {
        interruptThisThread();
        try {
            Thread.sleep(1);
        } catch (Exception e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Sets this thread's flag through a reference stored earlier, not through currentThread() (#2098). */
    public void interruptThroughAStoredReference() {
        Thread self = Thread.currentThread();
        Runnable task = () -> { };
        task.run();
        self.interrupt();
    }

    /** Sets this thread's flag through a method reference bound to it, {@code self::interrupt} (#2118). */
    public void interruptThroughABoundReference() {
        Thread self = Thread.currentThread();
        Runnable restore = self::interrupt;
        restore.run();
    }

    /**
     * Interrupts a subclass-typed thread through {@code w::interrupt}: the reference's captured type
     * is the subclass, and the woven link must still bind (#2118 review).
     */
    public void interruptThroughASubclassTypedReference() {
        Waker waker = new Waker();
        Runnable wake = waker::interrupt;
        wake.run(); // not started: sets nothing that outlives it
    }

    /** A thread subclass that interrupts itself through {@code this::interrupt} (#2118 review). */
    public static final class Waker extends Thread {
        @Override
        public void run() {
            Runnable stop = this::interrupt;
            stop.run();
        }
    }

    /**
     * A thread that sets its own flag through {@code super::interrupt}, which javac compiles to a
     * synthetic method's {@code invokespecial} (#2146).
     */
    public static final class SuperInterruptingThread extends Thread {
        @Override
        public void run() {
            Runnable stop = super::interrupt;
            stop.run();
        }
    }

    /** Sets this thread's flag through an unbound {@code Thread::interrupt}, which captures nothing (#2118, #2146). */
    public void interruptThroughAnUnboundReference() {
        java.util.function.Consumer<Thread> restore = Thread::interrupt;
        restore.accept(Thread.currentThread());
    }

    /**
     * A thread whose {@code interrupt()} override ends in {@code super.interrupt()} (#2146 review):
     * mode 0 calls {@code interrupt()} on itself, mode 1 applies an unbound
     * {@code OverridingThread::interrupt} to itself, whose owner javac names as this class.
     */
    public static final class OverridingThread extends Thread {
        private final int mode;

        /** @param mode how {@link #run} interrupts this thread */
        public OverridingThread(int mode) {
            this.mode = mode;
        }

        @Override
        public void interrupt() {
            super.interrupt();
        }

        @Override
        public void run() {
            if (mode == 0) {
                interrupt();
            } else {
                java.util.function.Consumer<OverridingThread> stop = OverridingThread::interrupt;
                stop.accept(this);
            }
        }
    }

    /** Applies an unbound reference to an {@code interrupt()} override to a thread that is not this one (#2146 review). */
    public void interruptAnOverridingThreadThroughAnUnboundReference() {
        java.util.function.Consumer<OverridingThread> stop = OverridingThread::interrupt;
        stop.accept(new OverridingThread(0)); // not started: sets nothing that outlives it
    }

    /** Applies an unbound {@code Thread::interrupt}, typed for a subclass, to a thread that is not this one (#2146 review). */
    public void interruptAnotherThroughAnUnboundReference() {
        java.util.function.Consumer<Waker> stop = Thread::interrupt;
        stop.accept(new Waker()); // not started: sets nothing that outlives it
    }

    /** Interrupts a thread that is not this one (#2098). */
    public void interruptAnotherThread() {
        Thread other = new Thread(() -> { });
        other.interrupt(); // not started: sets nothing that outlives it
    }

    /**
     * Interrupts {@code other} or this thread, chosen at a join: with {@code another} the receiver
     * comes from the branch that does not call {@code currentThread()} (#2098 review).
     *
     * @param another whether to interrupt a thread that is not this one
     */
    public void interruptEitherThread(boolean another) {
        Thread other = new Thread(() -> { });
        (another ? other : Thread.currentThread()).interrupt();
    }

    /** Sets this thread's interrupt flag, as a task that restores one would. */
    private static void interruptThisThread() {
        Thread.currentThread().interrupt();
    }

    /**
     * A dispatcher that extends {@code Thread} and sets its own flag the way such a class writes it,
     * {@code interrupt()} with no receiver, which javac compiles with this class as the owner (#2118).
     */
    public static class SelfInterruptingThread extends Thread {

        /** Sets its own flag, then clears it the same way, {@code interrupted()} with no class named. */
        @Override
        public void run() {
            interrupt();
            interrupted();
        }

        /**
         * Interrupts {@code other}, a thread that is not the caller, through this class (#2118).
         *
         * @param other the thread to interrupt
         */
        public static void interruptAnother(SelfInterruptingThread other) {
            other.interrupt();
        }

        /**
         * Drains {@code work}, calling its own {@code interrupt()} inside the range a loop-leaving
         * catch protects (#2118 review): the call is the flag's set, not a call to probe.
         *
         * @param work the queue to drain
         */
        public void interruptInsideALoop(BlockingQueue<String> work) {
            while (!work.isEmpty()) {
                try {
                    interrupt();
                    work.take();
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        /** Sets the calling thread's flag through {@code currentThread()} named on this class (#2118 review). */
        @SuppressWarnings("static-access")
        public static void interruptThroughTheSubclassesCurrentThread() {
            SelfInterruptingThread.currentThread().interrupt();
        }
    }

    /** A thread whose statics hide {@code Thread}'s: neither touches the calling thread (#2118 review). */
    public static class HidingThread extends Thread {

        private static final Thread ELSEWHERE = new Thread(() -> { });

        /** @return {@code false}, without touching any flag */
        public static boolean interrupted() {
            return false;
        }

        /** @return a thread that is not the caller */
        public static Thread currentThread() {
            return ELSEWHERE;
        }

        /** Calls the hiding statics as a subclass would, by their bare names. */
        public static void callTheHidingStatics() {
            interrupted();
            currentThread().interrupt(); // ELSEWHERE is never started, so this sets nothing that lasts
        }
    }

    /** No thread, but with methods named like {@code Thread}'s (#2118 review). */
    public static class NotAThread {

        private boolean stopped;

        /** Marks this object stopped. */
        public void interrupt() {
            stopped = true;
        }

        /** @return {@code false} */
        public static boolean interrupted() {
            return false;
        }

        /** @return whether its own interrupt() ran, after calling both by their bare names */
        public boolean stopThroughItsOwnMethods() {
            interrupt();
            interrupted();
            return stopped;
        }
    }

    /**
     * Takes under a lock released in a finally, inside a loop that stops on an interrupt
     * (#2117 review): the interrupt the take throws passes through the finally first.
     */
    public void takeUnderALockUntilInterrupted() {
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        BlockingQueue<String> work = new LinkedBlockingQueue<>();
        while (true) {
            try {
                lock.lock();
                try {
                    work.take();
                } finally {
                    lock.unlock();
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * Drains a queue, building a holder from a call and interrupting another thread inside the
     * range a loop-leaving catch protects (#2117 review): only the call and the take are probed.
     */
    public void constructAndInterruptInsideALoop() {
        BlockingQueue<String> work = new LinkedBlockingQueue<>(java.util.List.of("one"));
        Thread other = new Thread(() -> { });
        while (!work.isEmpty()) {
            try {
                StringBuilder holder = new StringBuilder(String.valueOf(calls));
                other.interrupt();
                work.take();
                holder.setLength(0);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** A thread's own loop: exiting {@code run()} on an interrupt is its interruption policy. */
    public static class Worker implements Runnable {

        private final BlockingQueue<String> work = new LinkedBlockingQueue<>(java.util.List.of("one"));

        /** Takes work until there is none, and stops when interrupted. */
        @Override
        public void run() {
            while (!work.isEmpty()) {
                try {
                    work.take();
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }
}
