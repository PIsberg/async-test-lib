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
}
