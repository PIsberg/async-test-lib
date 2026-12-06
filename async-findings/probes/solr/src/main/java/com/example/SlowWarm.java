package com.example;

import org.apache.solr.core.AbstractSolrEventListener;
import org.apache.solr.core.SolrCore;
import org.apache.solr.search.SolrIndexSearcher;

/** newSearcher listener that sleeps -Dwarm.ms (default 0), to widen the window where a commit waits for its searcher. */
public class SlowWarm extends AbstractSolrEventListener {
  public SlowWarm(SolrCore core) { super(core); }
  @Override public void newSearcher(SolrIndexSearcher newSearcher, SolrIndexSearcher currentSearcher) {
    System.err.println("SLOWWARM newSearcher current=" + (currentSearcher != null));
    try { Thread.sleep(Long.getLong("warm.ms", 0L)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
  }
}
