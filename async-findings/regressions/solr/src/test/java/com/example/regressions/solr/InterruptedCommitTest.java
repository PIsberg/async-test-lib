package com.example.regressions.solr;

// caught-by #1996: INVARIANT

import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.MapSolrParams;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.solr.Runs.causeChain;
import static com.example.regressions.solr.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Solr 10.1.0, embedded ({@code EmbeddedSolrServer}): a thread interrupted while
 * {@code commit(waitSearcher=true)} waits for its new searcher gets no exception and loses the
 * interrupt flag, and the commit returns before that searcher is registered, so a search right after
 * it misses the document the commit was for (async-findings report 135, #1996). The catch of
 * {@code InterruptedException | ExecutionException} around {@code waitSearcher[0].get()} in
 * {@code DirectUpdateHandler2.commit} (line 945) logs the exception and neither rethrows it nor
 * restores the flag. SOLR-7022, open, covers the logged error from that catch, not the lost flag or
 * the early return. The report saw it in 5 of 10 interrupted commits; the other 5 lost the flag in
 * {@code SolrCore.getSearcher} instead, waiting for the previous commit's searcher, which this test
 * rules out by letting each round's searcher register before the next round.
 *
 * <p>Each round two workers share one core under {@code target/}: the worker adds a document and
 * commits with {@code waitSearcher=true}, the canceller interrupts it once it waits for the new
 * searcher, whose warm-up {@link HeldWarming} holds until the worker has looked at the result. The
 * invariant: a commit that returns normally either leaves its document searchable or keeps the
 * interrupt, so the caller can tell the two apart. The twin runs the same commit on a thread of its
 * own that nobody interrupts and waits for it with {@code Future.get}, which turns the interrupt into
 * {@code InterruptedException}; it asserts that the worker saw the interrupt and that the document
 * is searchable once the commit has finished.
 */
class InterruptedCommitTest {

    private static final String CORE = "c1";
    private static final int ROUNDS = 5;

    /** One round's document, the worker thread, and what its commit ended in. */
    private static final class Round {
        final HeldWarming.Hold hold = new HeldWarming.Hold();
        volatile Thread worker;
        volatile String waitingIn = "not seen";
    }

    private static Path solrHome(String name) throws Exception {
        Path home = Path.of("target", "solr-" + name + "-" + System.nanoTime()).toAbsolutePath();
        for (String file : new String[] {"solr.xml", "c1/core.properties", "c1/conf/schema.xml", "c1/conf/solrconfig.xml"}) {
            Path target = home.resolve(file);
            Files.createDirectories(target.getParent());
            try (InputStream in = InterruptedCommitTest.class.getResourceAsStream("/solrhome/" + file)) {
                Files.copy(in, target);
            }
        }
        return home;
    }

    private static long searchable(EmbeddedSolrServer solr) throws Exception {
        return solr.query(CORE, new MapSolrParams(Map.of("q", "*:*", "rows", "0"))).getResults().getNumFound();
    }

    /** The frame that called {@code FutureTask.get}, when {@code thread} is parked inside one. */
    private static String waitingForFuture(Thread thread) {
        if (thread.getState() != Thread.State.WAITING) {
            return null;
        }
        StackTraceElement[] stack = thread.getStackTrace();
        for (int i = 0; i + 1 < stack.length; i++) {
            if (stack[i].getClassName().equals("java.util.concurrent.FutureTask") && stack[i].getMethodName().equals("get")) {
                return stack[i + 1].toString();
            }
        }
        return null;
    }

    private static void run(boolean isolated) throws Throwable {
        ExecutorService committer = Executors.newSingleThreadExecutor();
        try (EmbeddedSolrServer solr = new EmbeddedSolrServer(solrHome(isolated ? "isolated" : "interrupted"), CORE)) {
            solr.commit(CORE); // the first searcher, with nothing held
            AtomicInteger bodies = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                boolean worker = body % 2 == 0;
                Round round = rounds.computeIfAbsent(index, i -> new Round());
                if (worker) {
                    round.worker = Thread.currentThread();
                    SolrInputDocument doc = new SolrInputDocument();
                    doc.addField("id", "order-" + index);
                    solr.add(CORE, doc);
                    HeldWarming.holdNext(round.hold);
                }
                AsyncTestContext.rendezvous(); // the document is added, the next warm-up will be held
                if (!worker) {
                    if (!round.hold.started.await(60, TimeUnit.SECONDS)) {
                        throw new AssertionError("no new searcher started warming in round " + index);
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    String in;
                    while ((in = waitingForFuture(round.worker)) == null) {
                        if (System.nanoTime() > deadline) {
                            throw new AssertionError("the worker never waited for the new searcher in round " + index);
                        }
                        Thread.onSpinWait();
                    }
                    round.waitingIn = in;
                    round.worker.interrupt();
                    return;
                }
                long expected = index + 1;
                String outcome;
                Future<?> commit = null;
                try {
                    if (isolated) {
                        commit = committer.submit(() -> solr.commit(CORE, true, true));
                        commit.get();
                    } else {
                        solr.commit(CORE, true, true);
                    }
                    outcome = "returned normally";
                } catch (InterruptedException e) {
                    outcome = "InterruptedException";
                }
                boolean flagKept = Thread.interrupted(); // this worker goes on to the next round
                long seen = searchable(solr);
                round.hold.release.countDown();
                if (commit != null) {
                    try {
                        commit.get(60, TimeUnit.SECONDS);
                    } catch (ExecutionException e) {
                        throw new AssertionError("the isolated commit failed in round " + index, e.getCause());
                    }
                }
                rounds.remove(index);
                if (outcome.equals("returned normally") && !flagKept && seen < expected) {
                    throw new AssertionError("commit(waitSearcher=true), interrupted while waiting in " + round.waitingIn
                            + ", returned normally with the interrupt flag cleared in round " + index
                            + ", and its document was not searchable: " + seen + " of " + expected + " found");
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (searchable(solr) < expected) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the document of round " + index + " never became searchable");
                    }
                    Thread.onSpinWait();
                }
                if (isolated && !outcome.equals("InterruptedException")) {
                    throw new AssertionError("the interrupted worker's Future.get " + outcome + " in round " + index
                            + ", expected InterruptedException");
                }
            });
            long total = searchable(solr);
            if (total != ROUNDS) {
                throw new AssertionError(total + " documents searchable after " + ROUNDS + " rounds");
            }
        } finally {
            committer.shutdownNow();
        }
    }

    @Test
    void anInterruptedCommitReturnsNormallyWithTheFlagClearedBeforeItsDocumentIsSearchable() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("returned normally with the interrupt flag cleared")
                && chain.contains("and its document was not searchable: 0 of 1 found"), chain);
    }

    @Test
    void aCommitOnAThreadNobodyInterruptsCompletesAndTheWorkerSeesTheInterrupt() throws Throwable {
        run(true);
    }
}
