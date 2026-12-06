package com.example;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.neo4j.graphdb.*;
import se.deversity.asynctest.AsyncTest;

/** Eight workers write the same counter node and a uniquely constrained label in embedded Neo4j; detectAll on. */
class GraphTest {
    static final Label C = Label.label("C"), U = Label.label("U");
    static final AtomicLong committed = new AtomicLong(), dupes = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        Db.start();
        try (Transaction tx = Db.db.beginTx()) { tx.createNode(C).setProperty("n", 0L); tx.commit(); }
        try (Transaction tx = Db.db.beginTx()) { tx.schema().constraintFor(U).assertPropertyIsUnique("k").create(); tx.commit(); }
    }

    @AsyncTest(threads = 8, invocations = 300, detectAll = true, timeoutMs = 280_000, useVirtualThreads = false)
    void counterAndUnique() {
        while (true) {
            try (Transaction tx = Db.db.beginTx()) {
                var n = tx.findNodes(C).next(); tx.acquireWriteLock(n);
                n.setProperty("n", (Long) n.getProperty("n") + 1);
                tx.execute("MERGE (u:U {k: $k})", Map.of("k", committed.get() % 20)).close();
                tx.commit(); committed.incrementAndGet(); return;
            } catch (TransientFailureException e) { /* retry */ }
        }
    }

    @AfterAll
    static void report() {
        try (Transaction tx = Db.db.beginTx()) {
            System.out.println("RESULT committed=" + committed + " counter=" + tx.findNodes(C).next().getProperty("n") + " uniqueNodes=" + tx.findNodes(U).stream().count());
        }
        Db.stop();
    }
}
