package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * SERIALIZABLE read-then-write increments of one counter on a NativeStore (-Dprobe.store=lmdb for LmdbStore).
 * A transaction that throws is run again, so every increment whose commit returned must be in the counter.
 * Holds on 6.1.0; the 6.2.0 milestones and snapshots lose increments (report 84, finding 5).
 * Run with -Drdf4j.version=6.2.0-M4 or 6.2.0-SNAPSHOT to compare, and with -Dprobe.agent= (agent off): with the
 * agent the run took 161 s instead of 6 s on 2026-12-06 and kept all 400 increments on 6.2.0-M4, while agent-free it
 * kept 387 of 400 on 6.2.0-M4 and 400 of 400 on 6.1.0.
 */
class SerializableIncrementProbeTest {
    static SailRepository repo;
    static final AtomicInteger committed = new AtomicInteger();

    @BeforeAll
    static void open() throws Exception {
        repo = Db.open(System.getProperty("probe.store", "native"), Db.dir());
        try (RepositoryConnection c = repo.getConnection()) {
            c.add(Serial.COUNTER, Serial.VALUE, Db.VF.createLiteral(0L));
        }
    }

    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 300_000, useVirtualThreads = false)
    void increment() throws Exception {
        Serial.commit(repo, IsolationLevels.SERIALIZABLE, c -> {
            long v = Serial.values(c).get(0);
            c.remove(Serial.COUNTER, Serial.VALUE, Db.VF.createLiteral(v));
            c.add(Serial.COUNTER, Serial.VALUE, Db.VF.createLiteral(v + 1));
        }, new AtomicInteger(), new ConcurrentHashMap<>());
        committed.incrementAndGet();
    }

    @AfterAll
    static void everyCommittedIncrementIsThere() {
        try (RepositoryConnection c = repo.getConnection()) {
            System.out.println("RESULT committed=" + committed + " counter=" + Serial.values(c));
            assertEquals(List.of((long) committed.get()), Serial.values(c), "counter after " + committed + " committed increments");
        } finally {
            repo.shutDown();
        }
    }
}
