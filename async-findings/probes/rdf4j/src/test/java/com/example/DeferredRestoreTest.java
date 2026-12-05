package com.example;

import java.util.concurrent.CountDownLatch;
import se.deversity.asynctest.AsyncTest;

/**
 * About async-test-lib itself, no RDF4J. All but swallowed() restore the interrupt, only not inside the catch
 * block; the two retry methods have the shapes of SailSourceBranch.removeThisFromPendingWithoutCausingDeadlock
 * and AbstractSailConnection.rollback.
 * Run with -Dtest=DeferredRestoreTest -Dprobe.stuck=true and the agent on, and read the InterruptMonitor report.
 */
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "probe.stuck", matches = "true")
class DeferredRestoreTest {
    /** The restore is in an enclosing finally, driven by a flag. */
    static void flagThenFinally(CountDownLatch done) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    done.await();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The exception is kept, and the restore and rethrow follow the work. */
    static void keepThenRethrow(CountDownLatch done) throws InterruptedException {
        InterruptedException kept = null;
        try {
            done.await();
        } catch (InterruptedException e) {
            kept = e;
            done.await();
        }
        if (kept != null) {
            Thread.currentThread().interrupt();
            throw kept;
        }
    }

    /** Retry inside the handler; the second handler leaves the loop and the outer finally restores. */
    static void retryInHandler(CountDownLatch done) {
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
    }

    /** Keep the exception, retry in the handler, rethrow after the work if it is still wanted. */
    static void retryThenRethrow(CountDownLatch done, boolean active) throws InterruptedException {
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
        if (active && kept != null) {
            Thread.currentThread().interrupt();
            throw kept;
        }
    }

    /** Positive control: swallowed. */
    static void swallowed(CountDownLatch done) {
        try {
            done.await();
        } catch (InterruptedException e) {
            done.countDown();
        }
    }

    @AsyncTest(threads = 4, invocations = 5, detectAll = true)
    void all() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(0);
        flagThenFinally(done);
        keepThenRethrow(done);
        retryInHandler(done);
        retryThenRethrow(done, true);
        swallowed(done);
    }
}
