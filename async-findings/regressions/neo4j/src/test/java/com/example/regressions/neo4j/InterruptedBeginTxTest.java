package com.example.regressions.neo4j;

// caught-by #1990: INVARIANT

import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.connectors.HttpConnector;
import org.neo4j.configuration.connectors.HttpsConnector;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.dbms.api.DatabaseManagementServiceBuilder;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Transaction;
import org.neo4j.kernel.availability.AvailabilityRequirement;
import org.neo4j.kernel.availability.DatabaseAvailabilityGuard;
import org.neo4j.kernel.internal.GraphDatabaseAPI;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.example.regressions.neo4j.Runs.causeChain;
import static com.example.regressions.neo4j.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Neo4j embedded 2026.10.2 (Community) {@code DatabaseAvailabilityGuard}: a thread interrupted
 * while {@code db.beginTx()} waits for an unavailable database fails with
 * {@code TransactionFailureException} "Timeout waiting for database to become available" and its
 * interrupt flag is cleared (async-findings report 130, #1990; not reported upstream).
 * {@code availability(long)} catches the {@code InterruptedException} of its own
 * {@code Thread.sleep(10)} and calls {@code Thread.interrupted()}, which clears the flag, where
 * {@code Thread.currentThread().interrupt()} would restore it. The report saw the flag cleared
 * after 309 ms of a {@code beginTx} interrupted at 300 ms, and set with the patched class.
 *
 * <p>The database runs embedded under {@code target/}, held unavailable by an
 * {@link AvailabilityRequirement} for the whole run, as during startup, recovery or shutdown. Each
 * round two workers meet: the waiter starts a transaction, and once it sleeps in the wait the
 * interrupter interrupts it. The invariant: an interrupted wait leaves the interrupt flag set when
 * it ends, so the caller can still see it was asked to stop. The twin waits in the application
 * instead, with the non-blocking {@code GraphDatabaseService.isAvailable()} and its own
 * {@code Thread.sleep(10)}, restoring the flag when that sleep is interrupted; once the requirement is lifted
 * the same wait commits a node, so the twin cannot pass by never reaching the database.
 */
class InterruptedBeginTxTest {

    private static final int ROUNDS = 10;
    private static final Label DONE = Label.label("Done");

    /** The waiting thread of one round and what its wait ended in. */
    private static final class Round {
        volatile Thread waiter;
        volatile boolean waiting;
        volatile boolean interrupterDone;
        volatile boolean interruptSent;
        volatile String outcome = "never ran";
    }

    /**
     * Embedded and offline: no Bolt, HTTP or HTTPS connector binds a port, fleet discovery
     * broadcasts nothing, and usage-data reporting (UDC) and Bolt telemetry are off, so nothing
     * phones home; CI blocks egress.
     */
    private static DatabaseManagementService start(String name) throws IOException {
        Path home = Path.of("target", "neo4j-" + name).toAbsolutePath();
        if (Files.exists(home)) {
            try (Stream<Path> files = Files.walk(home)) {
                for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
        return new DatabaseManagementServiceBuilder(home)
                // Far past any stall, so beginTx() never times out before the interrupt lands
                .setConfig(GraphDatabaseInternalSettings.transaction_start_timeout, java.time.Duration.ofSeconds(60))
                .setConfig(BoltConnector.enabled, false)
                .setConfig(BoltConnector.server_bolt_telemetry_enabled, false)
                .setConfig(BoltConnector.enable_discovery, false)
                .setConfig(HttpConnector.enabled, false)
                .setConfig(HttpsConnector.enabled, false)
                .setConfig(GraphDatabaseSettings.udc_enabled, false)
                .setConfig(GraphDatabaseInternalSettings.udc_network_enabled, false)
                .build();
    }

    /** The application's own wait: polls without blocking, and an interrupt ends it with the flag set. */
    private static Transaction beginWhenAvailable(GraphDatabaseService db) throws InterruptedException {
        while (!db.isAvailable()) {
            Thread.sleep(10);
        }
        return db.beginTx();
    }

    private static void run(boolean ownWait) throws Throwable {
        DatabaseManagementService dbms = start(ownWait ? "own-wait" : "begin-tx");
        try {
            GraphDatabaseService db = dbms.database(GraphDatabaseSettings.DEFAULT_DATABASE_NAME);
            DatabaseAvailabilityGuard guard = ((GraphDatabaseAPI) db).getDependencyResolver()
                    .resolveDependency(DatabaseAvailabilityGuard.class);
            AvailabilityRequirement unavailable = new AvailabilityRequirement("regression: database held unavailable");
            guard.require(unavailable);
            String call = ownWait ? "wait on isAvailable() and Thread.sleep" : "db.beginTx()";
            AtomicInteger bodies = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                boolean interrupter = body % 2 == 0;
                Round round = rounds.computeIfAbsent(index, i -> new Round());
                if (!interrupter) {
                    round.waiter = Thread.currentThread();
                }
                AsyncTestContext.rendezvous(); // the database is unavailable, the waiter known
                if (interrupter) {
                    try {
                        // Interrupt only once the waiter sleeps inside its wait.
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        while (!(round.waiting && round.waiter.getState() == Thread.State.TIMED_WAITING)) {
                            if (System.nanoTime() > deadline) {
                                throw new AssertionError("the waiter never started waiting in round " + index);
                            }
                            Thread.onSpinWait();
                        }
                        round.waiter.interrupt();
                        round.interruptSent = true;
                    } finally {
                        round.interrupterDone = true;
                    }
                } else {
                    round.waiting = true;
                    String ended;
                    try {
                        if (ownWait) {
                            try (Transaction tx = beginWhenAvailable(db)) {
                                ended = "began a transaction";
                            }
                        } else {
                            try (Transaction tx = db.beginTx()) {
                                ended = "began a transaction";
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt(); // the application keeps the request to stop
                        ended = "threw InterruptedException";
                    } catch (RuntimeException e) {
                        ended = "threw " + e.getClass().getName() + " (" + String.valueOf(e.getMessage()).lines().findFirst().orElse("")
                                + ")";
                    }
                    // Read the flag only once the interrupt has surely been delivered.
                    while (!round.interrupterDone) {
                        Thread.onSpinWait();
                    }
                    boolean set = Thread.interrupted(); // clears it: this worker goes on to the next round
                    round.outcome = ended + " with the interrupt flag " + (set ? "set" : "cleared")
                            + (round.interruptSent ? "" : " (no interrupt sent)");
                }
                AsyncTestContext.rendezvous(); // the wait has ended
                if (!interrupter) {
                    rounds.remove(index);
                    if (!round.outcome.endsWith("with the interrupt flag set")) {
                        throw new AssertionError("an interrupted " + call + " on a database held unavailable "
                                + round.outcome + " in round " + index + ", expected the flag set");
                    }
                }
            });
            assertEquals(ROUNDS * 2, bodies.get(), "bodies run");
            guard.fulfill(unavailable);
            try (Transaction tx = ownWait ? beginWhenAvailable(db) : db.beginTx()) {
                tx.createNode(DONE);
                tx.commit();
            }
            try (Transaction tx = db.beginTx()) {
                assertEquals(1, tx.findNodes(DONE).stream().count(), "nodes committed once the database is available");
            }
        } finally {
            dbms.shutdown();
        }
    }

    @Test
    void anInterruptedBeginTxOnAnUnavailableDatabaseTimesOutAndClearsTheFlag() {
        Throwable thrown = assertThrows(AssertionError.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("an interrupted db.beginTx() on a database held unavailable threw")
                && chain.contains("Timeout waiting for database to become available")
                && chain.contains("with the interrupt flag cleared in round"), chain);
    }

    @Test
    void anInterruptedWaitOfTheApplicationKeepsTheFlagAndThenCommits() throws Throwable {
        run(true);
    }
}
