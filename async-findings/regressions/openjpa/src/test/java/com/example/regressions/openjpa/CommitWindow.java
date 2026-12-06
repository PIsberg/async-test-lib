package com.example.regressions.openjpa;

import org.apache.openjpa.lib.jdbc.AbstractJDBCListener;
import org.apache.openjpa.lib.jdbc.JDBCEvent;
import se.deversity.asynctest.AsyncTestContext;

/**
 * An OpenJPA {@code openjpa.jdbc.JDBCListeners} plugin that holds one commit open between OpenJPA's
 * query cache eviction and the database commit, as a slow commit would. {@code BrokerImpl} tells the
 * query cache which types changed first and commits the JDBC connection after, so the listener's
 * {@code beforeCommit} runs inside that window. Only a thread that armed it waits: it lines up with
 * the other worker twice, once to let it query and once when that query has returned.
 */
public class CommitWindow extends AbstractJDBCListener {

    private static final ThreadLocal<Boolean> ARMED = ThreadLocal.withInitial(() -> false);

    /** Makes the calling thread's next JDBC commit wait for the other worker's query. */
    static void armForThisThread() {
        ARMED.set(true);
    }

    @Override
    public void beforeCommit(JDBCEvent event) {
        if (ARMED.get()) {
            ARMED.set(false);
            AsyncTestContext.rendezvous(); // the query cache has evicted Counter; the row is not committed
            AsyncTestContext.rendezvous(); // the other worker's query has returned
        }
    }
}
