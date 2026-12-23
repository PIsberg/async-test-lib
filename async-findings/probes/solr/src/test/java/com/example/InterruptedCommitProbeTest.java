package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.SolrInputDocument;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A thread blocked in commit(waitSearcher=true) is interrupted while the new searcher warms (a newSearcher listener
 * sleeps 1,500 ms; the interrupt comes 400 ms into the commit). The caller must learn of the interrupt: either commit
 * throws, or it returns with the interrupt flag still set. Two committers at a time, 5 rounds.
 */
class InterruptedCommitProbeTest {
    static EmbeddedSolrServer s;
    static final AtomicInteger ids = new AtomicInteger(), commits = new AtomicInteger(), lost = new AtomicInteger(), returnedBeforeSearchable = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("warm.ms", "1500");
        s = Env.open(Env.home());
        s.commit("c1");
    }

    @AsyncTest(threads = 2, invocations = 5, timeoutMs = 300_000, useVirtualThreads = false)
    void interruptedCommit() throws Exception {
        String id = "i" + ids.incrementAndGet();
        SolrInputDocument d = new SolrInputDocument();
        d.addField("id", id);
        s.add("c1", d);
        Thread committer = Thread.currentThread();
        Thread interrupter = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            committer.interrupt();
        });
        interrupter.start();
        boolean threw = false;
        try {
            s.commit("c1", true, true);
        } catch (Exception e) {
            threw = true;
        }
        interrupter.join();
        boolean flagKept = Thread.interrupted(); // also clears it, so the worker thread is clean for the next round
        commits.incrementAndGet();
        if (!threw && !flagKept) {
            lost.incrementAndGet();
            long found = s.query("c1", new org.apache.solr.common.params.MapSolrParams(java.util.Map.of("q", "id:" + id, "rows", "0"))).getResults().getNumFound();
            if (found == 0) returnedBeforeSearchable.incrementAndGet();
        }
    }

    @AfterAll
    static void report() throws Exception {
        // the core must still work: a fix that lets the interrupt close the index or transaction log files must not pass
        SolrInputDocument after = new SolrInputDocument();
        after.addField("id", "after");
        s.add("c1", after);
        s.commit("c1");
        long afterFound = s.query("c1", new org.apache.solr.common.params.MapSolrParams(java.util.Map.of("q", "id:after", "rows", "0"))).getResults().getNumFound();
        s.close();
        System.out.println("CORE still serves a write after the run: " + (afterFound == 1));
        assertEquals(1, afterFound, "the core no longer serves writes after the interrupted commits");
        System.out.println("RESULT interrupted commits=" + commits + " returned normally with the interrupt cleared=" + lost + " (of those, own doc not yet searchable=" + returnedBeforeSearchable + ")");
        assertEquals(0, lost.get(), "interrupted commits that returned normally and cleared the interrupt");
    }
}
