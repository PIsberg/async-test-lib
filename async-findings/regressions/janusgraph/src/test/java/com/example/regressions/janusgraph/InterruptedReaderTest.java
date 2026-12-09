package com.example.regressions.janusgraph;

// caught-by #1926: INVARIANT

import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.janusgraph.core.JanusGraphTransaction;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.janusgraph.Runs.causeChain;
import static com.example.regressions.janusgraph.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JanusGraph 1.2.0 on BerkeleyJE (com.sleepycat:je 18.3.12): one thread interrupted while it reads
 * leaves the embedded graph refusing every later transaction, on every thread, until the JVM
 * restarts (async-findings report 85, defect 1, #1926; upstream JanusGraph#2120, open). BerkeleyJE
 * invalidates its whole environment when a thread is interrupted inside it, and JanusGraph keeps
 * using that environment. The report needed 1 to 5 interrupts in every run, and 20 of 20
 * transactions still failed 5 s later.
 *
 * <p>Each round, one worker reads in a loop on one embedded BerkeleyJE graph while the other waits
 * 20 to 26 ms, interrupts it and tells it to stop; once both are back, the worker that was not
 * interrupted commits one new vertex. The invariant: that commit returns. The twin does the same
 * with a stop flag alone, the cancellation that leaves the thread's interrupt status alone.
 */
class InterruptedReaderTest {

    private static final int ROUNDS = 50;

    private static final class Round {
        final CountDownLatch reading = new CountDownLatch(1);
        volatile Thread reader;
        volatile boolean stop;
    }

    private static JanusGraph open() throws Exception {
        Path target = Path.of("target");
        Files.createDirectories(target);
        // Not a @TempDir: an invalidated environment can keep its files open, and Windows then
        // refuses the clean-up that would fail the test for a reason of its own.
        Path dir = Files.createTempDirectory(target, "berkeleyje-");
        return JanusGraphFactory.build().set("storage.backend", "berkeleyje")
                .set("storage.directory", dir.toString()).open();
    }

    private void run(boolean interrupt) throws Throwable {
        JanusGraph g = open();
        try {
            AtomicInteger bodies = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                Round round = rounds.computeIfAbsent(index, i -> new Round());
                if (body % 2 == 0) {
                    round.reader = Thread.currentThread();
                    round.reading.countDown();
                    for (int i = 0; !round.stop; i++) {
                        JanusGraphTransaction tx = null;
                        try {
                            tx = g.newTransaction();
                            tx.traversal().V().has("name", "none" + i).hasNext();
                            tx.commit();
                        } catch (RuntimeException e) {
                            // the interrupted read, and every read after it, is allowed to fail
                        } finally {
                            if (tx != null && tx.isOpen()) {
                                try {
                                    tx.rollback();
                                } catch (RuntimeException e) {
                                    // as above
                                }
                            }
                        }
                    }
                    Thread.interrupted(); // this worker goes on to the next round
                    AsyncTestContext.rendezvous();
                } else {
                    round.reading.await();
                    Thread.sleep(20 + index % 7);
                    if (interrupt) {
                        round.reader.interrupt();
                    }
                    round.stop = true;
                    AsyncTestContext.rendezvous();
                    try {
                        JanusGraphTransaction tx = g.newTransaction();
                        tx.addVertex("name", "after" + index);
                        tx.commit();
                    } catch (RuntimeException e) {
                        throw new AssertionError("a commit on another thread failed after round " + index
                                + " stopped its reader", e);
                    }
                }
            });
        } finally {
            try {
                g.close();
            } catch (RuntimeException e) {
                // an invalidated environment may refuse to close too
            }
        }
    }

    @Test
    void oneInterruptedReadMakesEveryLaterCommitFail() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("a commit on another thread failed") && chain.contains("ThreadInterruptedException"), chain);
    }

    @Test
    void aReaderStoppedByAFlagLeavesTheGraphWorking() throws Throwable {
        run(false);
    }
}
