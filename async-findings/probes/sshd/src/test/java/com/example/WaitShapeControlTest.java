package com.example;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import se.deversity.asynctest.AsyncTest;

/**
 * Controls for the SpuriousWakeupDetector report on SSHD: the three loop shapes its wait sites have,
 * each correct, each in its own nested class so a report names the shape.
 */
class WaitShapeControlTest {
    static final class Flag {
        boolean done;

        synchronized void set() {
            done = true;
            notifyAll();
        }
    }

    static Flag signalledSoon() {
        Flag f = new Flag();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            f.set();
        });
        t.start();
        return f;
    }

    /** DefaultSshFuture.await0: a check before the loop, then for(;;) with the wait first and the check after it. */
    @Nested
    class CheckBeforeAndAfterWait {
        @AsyncTest(threads = 6, invocations = 20, detectAll = true)
        void body() throws InterruptedException {
            Flag f = signalledSoon();
            synchronized (f) {
                if (f.done) return;
                for (;;) {
                    try {
                        f.wait(1000);
                    } catch (InterruptedException e) {
                        throw e;
                    }
                    if (f.done) return;
                }
            }
        }
    }

    /** AbstractClientChannel.waitFor: a for loop whose update clears a set, check at the top, wait at the bottom, interrupt caught. */
    @Nested
    class ForLoopWithUpdate {
        @AsyncTest(threads = 6, invocations = 20, detectAll = true)
        void body() {
            Flag f = signalledSoon();
            synchronized (f) {
                for (Set<String> cond = new java.util.HashSet<>();; cond.clear()) {
                    if (f.done) cond.add("done");
                    if (!cond.isEmpty()) return;
                    try {
                        f.wait(1000);
                    } catch (InterruptedException e) {
                        System.out.println("ignored");
                    }
                }
            }
        }
    }

    /** RemoteWindow.waitForCondition: a while loop around wait(millis, nanos). */
    @Nested
    class WhileWithNanos {
        @AsyncTest(threads = 6, invocations = 20, detectAll = true)
        void body() throws InterruptedException {
            Flag f = signalledSoon();
            long end = System.nanoTime() + 5_000_000_000L;
            synchronized (f) {
                while (System.nanoTime() < end) {
                    if (f.done) return;
                    f.wait(1000, 500);
                }
            }
        }
    }
}
