package com.example.regressions.solr;

// caught-by #1996: SPEC injectInterrupts

import com.example.regressions.usefulness.Usefulness;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.MapSolrParams;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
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
 * interrupt flag, and the commit returns before that searcher is registered (async-findings report
 * 135, #1996). The catch of {@code InterruptedException | ExecutionException} around
 * {@code waitSearcher[0].get()} in {@code DirectUpdateHandler2.commit} (the {@code get()} at line 944) logs the exception
 * and neither rethrows it nor restores the flag. SOLR-7022, open, covers the logged error from that
 * catch, not the lost flag or the early return. The report saw it in 5 of 10 interrupted commits; the
 * other 5 lost the flag in {@code SolrCore.getSearcher} instead, waiting for the previous commit's
 * searcher, which this test rules out by letting each round's searcher register before the round ends.
 *
 * <p>{@code injectInterrupts(true)} (#2041) does the interrupting and the judging (#2081): each round
 * one worker adds a document and commits with {@code waitSearcher=true} while {@link HeldWarming}
 * holds the new searcher's warm-up, so the commit waits until something interrupts it, and the
 * library interrupts the worker there and fails the round when the body returns normally with the
 * flag cleared. The early return is no longer asserted: the lost flag is the defect the library
 * judges. The twin runs the same commit on a thread of its own that nobody interrupts and waits for
 * it with {@code Future.get}, which turns the interrupt into {@code InterruptedException}; the body
 * lets it out, which passes the interrupt on. The twin requires that exception in every round and
 * every round's document searchable at the end; a failure while finishing a round is an error, since
 * {@code injectInterrupts} would take an exception for the interrupt passed on.
 */
class InterruptedCommitTest {

    private static final String CORE = "c1";
    private static final int ROUNDS = 5;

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

    private static void run(boolean isolated) throws Throwable {
        ExecutorService committer = Executors.newSingleThreadExecutor();
        try (EmbeddedSolrServer solr = new EmbeddedSolrServer(solrHome(isolated ? "isolated" : "interrupted"), CORE)) {
            solr.commit(CORE); // the first searcher, with nothing held
            AtomicInteger bodies = new AtomicInteger();
            AtomicInteger interrupted = new AtomicInteger();
            Usefulness.run(config(1, ROUNDS).injectInterrupts(true).build(), () -> {
                int index = bodies.getAndIncrement();
                SolrInputDocument doc = new SolrInputDocument();
                doc.addField("id", "order-" + index);
                solr.add(CORE, doc);
                HeldWarming.Hold hold = new HeldWarming.Hold();
                HeldWarming.holdNext(hold);
                Future<?> commit = null;
                try {
                    if (isolated) {
                        commit = committer.submit(() -> solr.commit(CORE, true, true));
                        try {
                            commit.get(); // waits until the interrupt: the warm-up is held
                        } catch (InterruptedException e) {
                            interrupted.incrementAndGet();
                            throw e;
                        }
                    } else {
                        solr.commit(CORE, true, true); // the same
                    }
                } finally {
                    // Let this round's searcher register, so the next commit never waits for it.
                    // An error, not an exception: injectInterrupts takes any exception for the interrupt passed on.
                    boolean flag = Thread.interrupted();
                    hold.release.countDown();
                    try {
                        if (commit != null) {
                            commit.get(60, TimeUnit.SECONDS);
                        }
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                        while (searchable(solr) < index + 1) {
                            if (System.nanoTime() > deadline) {
                                throw new AssertionError("the document of round " + index + " never became searchable");
                            }
                            Thread.onSpinWait();
                        }
                    } catch (Exception e) {
                        throw new AssertionError("round " + index + " did not finish its commit", e instanceof ExecutionException ? e.getCause() : e);
                    }
                    if (flag) {
                        Thread.currentThread().interrupt(); // what the commit left is what the library judges
                    }
                }
            });
            if (isolated && interrupted.get() != ROUNDS) {
                throw new AssertionError("Future.get threw InterruptedException in " + interrupted + " of " + ROUNDS + " rounds");
            }
            long total = searchable(solr);
            if (total != ROUNDS) {
                throw new AssertionError(total + " documents searchable after " + ROUNDS + " rounds");
            }
        } finally {
            committer.shutdownNow();
        }
    }

    @Test
    @Tag("async-finding-1996")
    void anInterruptedCommitReturnsNormallyWithTheFlagCleared() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("while it waited in FutureTask.get called from DirectUpdateHandler2.commit(")
                && chain.contains("was lost in round")
                && chain.contains("the body returned normally with the interrupt flag cleared"), chain);
    }

    @Test
    void aCommitOnAThreadNobodyInterruptsPassesTheInterruptOn() throws Throwable {
        run(true);
    }
}
