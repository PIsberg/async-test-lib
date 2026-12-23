package com.example.agentfixture;

/**
 * One method per bytecode shape a {@code wait} can sit in, for the weaver-level back-edge gate.
 *
 * <p>Never executed. {@code MissedSignalBackEdgeWeavingTest} weaves this class and reads the
 * instructions back, which is the only way to pin the shapes that do not terminate
 * ({@link #endlessWait}) and the only way to see the decision rather than a detector's reading of
 * it. The runtime twins live in {@code LoopWaitHandOffBean} and its siblings.
 */
public class WaitLoopShapesSample {

    private final Object monitor = new Object();
    private boolean ready;
    private boolean bail;

    /** A predicate loop: the test is at the top and a goto closes it. One back-edge mark. */
    public void whileLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            while (!ready) {
                long leftMillis = (deadline - System.nanoTime()) / 1_000_000L;
                if (leftMillis <= 0) {
                    break;
                }
                monitor.wait(leftMillis);
            }
        }
    }

    /**
     * A predicate loop whose deadline test, the body's last statement, javac compiles to a
     * conditional jump straight back to the head, so no goto closes it (#1551). The loop's own
     * exit test stands before the wait. One back-edge mark.
     */
    public void deadlineLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            while (!ready) {
                monitor.wait(5);
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /**
     * The deadline loop with more of the body after its test: a goto closes it, and the deadline's
     * return leaves past that goto (#1555). One mark, and the wait confirms itself on return.
     */
    public void deadlineLoopWithMoreBody() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            int polls = 0;
            while (!ready) {
                monitor.wait(5);
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
                polls++;
            }
            bail = polls > 0;
        }
    }

    /** The same poll written as do/while: waits before it reads the predicate. No mark. */
    public void doWhileLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            do {
                long leftMillis = (deadline - System.nanoTime()) / 1_000_000L;
                if (leftMillis <= 0) {
                    break;
                }
                monitor.wait(leftMillis);
            } while (!ready);
        }
    }

    /**
     * The do/while {@code DoWhileWaitHandOffBean} runs: the deadline clamps the wait instead of
     * guarding it, so the wait is always reached. Still no mark.
     */
    public void doWhileAlwaysWaits() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            do {
                long leftMillis = (deadline - System.nanoTime()) / 1_000_000L;
                monitor.wait(leftMillis > 0L ? leftMillis : 1L);
            } while (!ready && System.nanoTime() < deadline);
        }
    }

    /** Closed by continue, so the back-edge is a goto, but nothing is read first. No mark. */
    public void continueLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            while (true) {
                monitor.wait(10);
                if (!ready && System.nanoTime() < deadline) {
                    continue;
                }
                break;
            }
        }
    }

    /** A goto back-edge with no predicate anywhere. No mark, and no way to run it. */
    public void endlessWait() throws InterruptedException {
        synchronized (monitor) {
            while (true) {
                monitor.wait(10);
            }
        }
    }

    /** No loop at all: the shape the back-edge exists to tell apart. No mark. */
    public void ifGuarded() throws InterruptedException {
        synchronized (monitor) {
            if (!ready) {
                monitor.wait(20);
            }
        }
    }

    /**
     * A {@code break} compiled immediately in front of a {@code do}/{@code while}. No mark.
     *
     * <p>The one shape that separates the rotated-loop rule from a rule that merely looks for a
     * {@code goto} in front of the loop head: this has one, left by the {@code break}, but it
     * jumps clear of the loop instead of into its test. Loosening the rotated rule's range check
     * marks this {@code do}/{@code while} and stops reporting the bug it holds (#710).
     */
    public void breakThenDoWhile() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            while (true) {
                if (bail) {
                    break;
                }
                do {
                    long leftMillis = (deadline - System.nanoTime()) / 1_000_000L;
                    monitor.wait(leftMillis > 0L ? leftMillis : 1L);
                } while (!ready && System.nanoTime() < deadline);
                break;
            }
        }
    }

    /**
     * A do/while behind an entry guard that returns when the predicate already holds: the thread
     * reads the predicate before it ever waits, and again on every wakeup (#1605). One mark.
     */
    public void guardedDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (ready) {
                return;
            }
            do {
                monitor.wait(10);
            } while (!ready);
        }
    }

    /** cache2k's {@code Entry.waitForProcessing}: the same guard, the wait in a try (#1605). One mark. */
    public void guardedDoWhileCatchingTheInterrupt() {
        synchronized (monitor) {
            if (ready) {
                return;
            }
            boolean interrupted = false;
            do {
                try {
                    monitor.wait(10);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            } while (!ready);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The guard as an if that wraps the do/while: entered only while the predicate fails. One mark. */
    public void wrappedDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (!ready) {
                do {
                    monitor.wait(10);
                } while (!ready);
            }
        }
    }

    private Object item;

    /** The return guard on a null test: lands on the loop on IFNULL, as the back-edge repeats. One mark. */
    public void nullGuardedDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (item != null) {
                return;
            }
            do {
                monitor.wait(10);
            } while (item == null);
        }
    }

    /** The wrapping guard on a null test: jumps past the loop on IFNONNULL, the back-edge's opposite. One mark. */
    public void wrappedNullDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (item == null) {
                do {
                    monitor.wait(10);
                } while (item == null);
            }
        }
    }

    /** The same while the item is present: jumps past on IFNULL, the opposite of IFNONNULL. One mark. */
    public void wrappedNonNullDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (item != null) {
                do {
                    monitor.wait(10);
                } while (item != null);
            }
        }
    }

    /** An if in front of the do/while that falls into it either way: it guards nothing. No mark. */
    public void unrelatedIfThenDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (bail) {
                bail = false;
            }
            do {
                monitor.wait(10);
            } while (!ready);
        }
    }

    /** A return guard on another condition than the loop's: the wait still comes first. No mark. */
    public void otherGuardThenDoWhile() throws InterruptedException {
        synchronized (monitor) {
            if (!bail) {
                return;
            }
            do {
                monitor.wait(10);
            } while (!ready);
        }
    }

    private boolean isReady() {
        return ready;
    }

    /**
     * {@link #deadlineLastLoop} with its predicate read through a call (#2117 review): the shape a
     * call inserted between the receiver's load and the call, as the interrupt weaver's probe is,
     * could cost its mark. One mark.
     */
    public void calledPredicateDeadlineLast() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (isReady()) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (isReady()) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /**
     * A guard, then two exits after the wait, the predicate and last the deadline, whose test is
     * the back-edge (#1725). The predicate is read before the first wait and after each one. One mark.
     */
    public void deadlineLastLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** Apache MINA SSHD's {@code DefaultSshFuture.await0}: a second guard, a catch, branching exits. One mark. */
    public Object sshdAwait(long millis, boolean interruptible) throws InterruptedException {
        long now = System.currentTimeMillis();
        long end = now + millis;
        boolean notify = false;
        try {
            synchronized (monitor) {
                if (item != null) {
                    return item;
                }
                if (millis <= 0) {
                    item = monitor;
                    notify = item != null;
                    return null;
                }
                for (;;) {
                    try {
                        monitor.wait(end - now);
                    } catch (InterruptedException e) {
                        if (interruptible) {
                            now = System.currentTimeMillis();
                            throw e;
                        }
                    }
                    if (item != null) {
                        return item;
                    }
                    now = System.currentTimeMillis();
                    if (now >= end) {
                        notify = true;
                        return null;
                    }
                }
            }
        } finally {
            if (notify) {
                bail = true;
            }
        }
    }

    /** The same loop with work after the deadline test, so a goto closes it. One mark. */
    public void deadlineLastWithMoreBody() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            int polls = 0;
            if (ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
                polls++;
                bail = polls > 9;
            }
        }
    }

    /** The guard wraps the loop and the exits are breaks. One mark. */
    public void wrappedDeadlineLastLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (!ready) {
                for (;;) {
                    monitor.wait(5);
                    if (ready) {
                        break;
                    }
                    if (System.nanoTime() - deadline > 0) {
                        break;
                    }
                }
            }
            bail = true;
        }
    }

    /** No guard: the first wait comes before any read of the predicate. No mark. */
    public void unguardedDeadlineLast() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** The guard reads another field than the loop. No mark. */
    public void otherGuardDeadlineLast() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (bail) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** The guard reads the same field of another object. No mark. */
    public void otherObjectGuardDeadlineLast(WaitLoopShapesSample other) throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (other.ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** The guard leaves on the opposite of what the loop leaves on. No mark. */
    public void oppositeGuardDeadlineLast() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (!ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** The guard runs before the monitor is taken, so a notify in between is lost. No mark. */
    public void guardOutsideTheMonitor() throws InterruptedException {
        long deadline = System.nanoTime() + 20_000_000L;
        if (ready) {
            return;
        }
        synchronized (monitor) {
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** The guard does not cover every way into the loop. No mark. */
    public void sidesteppedGuard() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (!bail) {
                if (ready) {
                    return;
                }
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** A wakeup may go round again without reading the predicate. No mark. */
    public void sometimesUncheckedWakeup() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (bail) {
                    if (ready) {
                        return;
                    }
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** Two waits for each read of the predicate. No mark. */
    public void twoWaitsPerRead() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** An interrupted wait goes round again without the test. No mark. */
    public void interruptSkipsTheTest() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            for (;;) {
                try {
                    monitor.wait(5);
                    if (ready) {
                        return;
                    }
                } catch (InterruptedException e) {
                    bail = true;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** A caught exception enters the loop past the guard. No mark. */
    public void catchSidestepsTheGuard() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            try {
                Integer.parseInt(String.valueOf(item));
                if (ready) {
                    return;
                }
            } catch (NumberFormatException e) {
                bail = true;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** A wait between the guard and the loop. No mark. */
    public void waitAheadOfTheLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            monitor.wait(5);
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** A guard that does not always leave when the predicate holds. No mark. */
    public void halfHeartedGuard() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready && !bail) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    /** The guard reads the field through a local the loop reads another object through. No mark. */
    public void reassignedObject(WaitLoopShapesSample other) throws InterruptedException {
        synchronized (monitor) {
            WaitLoopShapesSample subject = other;
            long deadline = System.nanoTime() + 20_000_000L;
            if (subject.ready) {
                return;
            }
            subject = this;
            for (;;) {
                monitor.wait(5);
                if (subject.ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        }
    }

    private final java.util.concurrent.locks.Lock lock = new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.locks.Condition changed = lock.newCondition();

    /** The deadline-last loop around a condition, its guard under the lock (#1725). One mark. */
    public void conditionDeadlineLast() throws InterruptedException {
        lock.lock();
        try {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            for (;;) {
                changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** A condition's loop left by a return past the goto that closes it (#1732). One mark. */
    public void conditionLoopLeftEarly() throws InterruptedException {
        lock.lock();
        try {
            long deadline = System.nanoTime() + 20_000_000L;
            while (!ready) {
                changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
                Thread.onSpinWait();
            }
        } finally {
            lock.unlock();
        }
    }

    /** The same around an await whose result says whether to give up. One mark. */
    public void conditionLoopGivingUp() throws InterruptedException {
        lock.lock();
        try {
            while (!ready) {
                if (!changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    return;
                }
                Thread.onSpinWait();
            }
        } finally {
            lock.unlock();
        }
    }

    /** A loop around a helper that awaits: nothing but Object.wait makes a waiting helper. No mark. */
    public void conditionAwaitedInAHelper() throws InterruptedException {
        lock.lock();
        try {
            while (!ready) {
                conditionAwaitOnce();
            }
        } finally {
            lock.unlock();
        }
    }

    private void conditionAwaitOnce() throws InterruptedException {
        changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** A condition awaited behind an if: the defect. No mark. */
    public void conditionIfGuarded() throws InterruptedException {
        lock.lock();
        try {
            if (!ready) {
                changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        } finally {
            lock.unlock();
        }
    }

    /** The same with the guard in front of the lock, so a signal in between is lost. No mark. */
    public void guardOutsideTheLock() throws InterruptedException {
        long deadline = System.nanoTime() + 20_000_000L;
        if (ready) {
            return;
        }
        lock.lock();
        try {
            for (;;) {
                changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (ready) {
                    return;
                }
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** The lock is given up between the test and the next await. No mark. */
    public void relockedAfterTheTest() throws InterruptedException {
        lock.lock();
        try {
            long deadline = System.nanoTime() + 20_000_000L;
            if (ready) {
                return;
            }
            for (;;) {
                changed.await(5, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (ready) {
                    return;
                }
                lock.unlock();
                lock.lock();
                if (System.nanoTime() - deadline > 0) {
                    return;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** An if around a single wait, inside a loop that only counts. No mark. */
    public void ifGuardedInACountingLoop() throws InterruptedException {
        synchronized (monitor) {
            int rounds = 0;
            do {
                if (!ready) {
                    monitor.wait(5);
                }
                rounds++;
            } while (rounds < 3);
        }
    }

    /** The loop is here and the wait is in {@link #awaitOnce}. One mark, on this method. */
    public void crossMethodLoop() throws InterruptedException {
        synchronized (monitor) {
            long deadline = System.nanoTime() + 20_000_000L;
            while (!ready) {
                long leftMillis = (deadline - System.nanoTime()) / 1_000_000L;
                if (leftMillis <= 0) {
                    break;
                }
                awaitOnce(leftMillis);
            }
        }
    }

    /** Declared after its caller on purpose: a single pass cannot know this waits. */
    private void awaitOnce(long millis) throws InterruptedException {
        monitor.wait(millis);
    }

    /**
     * Guarded once, then a loop with two jumps back to its head: a {@code continue} in the middle
     * and the closing one after {@code work()}. A wakeup with {@code ready} set falls through to
     * {@code work()} and waits again, so the predicate does not cover every wait (#1733). Judged at
     * the first jump back, the code after it was not yet visited and the test on {@code ready}
     * looked like one that leaves.
     */
    public void continueBeforeTheWork() throws InterruptedException {
        synchronized (monitor) {
            if (ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (!ready) {
                    if (bail) {
                        continue;
                    }
                }
                bail = !bail;
            }
        }
    }

    /**
     * The twin of {@link #continueBeforeTheWork} that is correct: the test after the wait leaves,
     * so every wait is covered, and both jumps back (the {@code continue} and the closing one) are
     * marked (#1733).
     */
    public void continueAfterTheTest() throws InterruptedException {
        synchronized (monitor) {
            if (ready) {
                return;
            }
            for (;;) {
                monitor.wait(5);
                if (ready) {
                    return;
                }
                if (bail) {
                    continue;
                }
                bail = !bail;
            }
        }
    }
}
