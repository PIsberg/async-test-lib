package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.neo4j.kernel.availability.AvailabilityRequirement;
import org.neo4j.kernel.availability.DatabaseAvailabilityGuard;
import org.neo4j.kernel.internal.GraphDatabaseAPI;
import se.deversity.asynctest.AsyncTest;

/**
 * Upstream reproducer: a thread whose interrupt flag is set keeps it when it waits for an unavailable database.
 * The database is held unavailable (as during startup, recovery or shutdown) and several threads ask for it at
 * once, each with its interrupt flag set, as pool threads being stopped do.
 */
class AvailabilityInterruptProbeTest {
    static DatabaseAvailabilityGuard guard;
    static final AvailabilityRequirement held = new AvailabilityRequirement("probe: database held unavailable");
    static final LongAdder calls = new LongAdder();
    static final LongAdder lost = new LongAdder();

    @BeforeAll
    static void unavailableDatabase() throws Exception {
        Db.start();
        guard = ((GraphDatabaseAPI) Db.db).getDependencyResolver().resolveDependency(DatabaseAvailabilityGuard.class);
        guard.require(held);
    }

    @AsyncTest(threads = 8, invocations = 20, timeoutMs = 300_000, useVirtualThreads = false)
    void waitWhileInterrupted() {
        Thread.currentThread().interrupt();
        guard.isAvailable(1000);
        calls.increment();
        if (!Thread.interrupted()) { // reads and clears the flag for the next round
            lost.increment();
        }
    }

    @AfterAll
    static void verify() {
        guard.fulfill(held);
        Db.stop();
        System.out.println("RESULT isAvailable calls by an interrupted thread=" + calls.sum() + " came back with the flag cleared=" + lost.sum());
        assertEquals(0, lost.sum(), "isAvailable(millis) calls that cleared the caller's interrupt flag");
    }
}
