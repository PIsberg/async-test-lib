package com.example.regressions.solr;

import org.apache.solr.core.AbstractSolrEventListener;
import org.apache.solr.core.SolrCore;
import org.apache.solr.search.SolrIndexSearcher;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A {@code newSearcher} listener, named in {@code solrconfig.xml}, that holds the warming of the next
 * new searcher until the test releases it. It stands in for the report's listener that slept 1,500 ms:
 * a slow warm-up keeps a commit with {@code waitSearcher=true} waiting, and holding it on a latch
 * keeps the commit waiting exactly until the test has looked at what the commit returned.
 */
public class HeldWarming extends AbstractSolrEventListener {

    /** One warm-up to hold: counted down when it starts, waited on until the test releases it. */
    static final class Hold {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    private static volatile Hold next;

    public HeldWarming(SolrCore core) {
        super(core);
    }

    /** Holds the next new searcher's warm-up on {@code hold}. */
    static void holdNext(Hold hold) {
        next = hold;
    }

    @Override
    public void newSearcher(SolrIndexSearcher newSearcher, SolrIndexSearcher currentSearcher) {
        Hold hold = next;
        if (hold == null) {
            return;
        }
        next = null;
        hold.started.countDown();
        try {
            hold.release.await(120, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
