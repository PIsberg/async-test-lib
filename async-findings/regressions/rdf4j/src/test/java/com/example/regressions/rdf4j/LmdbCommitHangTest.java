package com.example.regressions.rdf4j;

// caught-by #1922: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.lmdb.LmdbStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.File;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static com.example.regressions.rdf4j.Runs.causeChain;
import static com.example.regressions.rdf4j.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse RDF4J 6.1.0 {@code LmdbStore} on Windows: a commit never returns after two removals made
 * on two threads, one after the other, with nothing running concurrently (async-findings report
 * 84, finding 2, #1922). A commit with no other transaction open must return. Confirmed by patch:
 * {@code PersistentSet.remove} begins a write transaction on the id-set environment and returns
 * without committing it, so a removal whose terms are all still used leaves that transaction open on
 * its thread. The next thread to grow the set commits a transaction it did not begin and then waits
 * in {@code mdb_txn_begin} for a writer lock that, on Windows, only the beginning thread can
 * release. The report saw no commit after 100 s on 6.0.1, 6.1.0 and 6.2.0-M1, and commits in 476 to
 * 507 ms with both steps on one thread; on Linux both orders committed, so the defective test is
 * enabled on Windows only, where the writer lock is a mutex owned by the thread that took it.
 *
 * <p>One round of two workers. The first loads 30,003 statements in one transaction and then
 * removes one statement whose three terms are all still used elsewhere; after the rendezvous the
 * second removes 30,000 statements in one transaction. The load and step 1 share a thread because a
 * removal on another thread right after a bulk load waits 30 s or more on the store's other Windows
 * defect (finding 3, also #1922), which is not the one asserted here; step 1 can still take about
 * 30 s for the same reason. The defective test asserts that the run of 80 s times out in step 2 and
 * that 15 s after step 2 began the second worker is inside {@code mdb_txn_begin} called from
 * {@code PersistentSetFactory.ensureResize}: the hang itself, not a slow commit. The worker is
 * released only when the runner's first worker thread exits at the end of the run, which abandons
 * the mutex; an application thread pool that keeps its threads waits forever. The twin makes both
 * removals on one worker, as the report's control did, and must leave exactly the two statements
 * neither step removes. The stores live under {@code target/}: a hung store keeps its files open,
 * and shutting it down would hang as well, so the defective run never shuts it down.
 *
 * <p>In the usefulness comparison's {@code @AsyncTest} defaults mode the workers are virtual
 * threads, and step 1 did not commit in 3 of 3 runs on Windows 11, JDK 25 (#2119): the first worker
 * waits in {@code mdb_txn_begin} from {@code TripleStore.startTransaction}, the removal's own begin
 * right after the load (a thread dump at 60 s, #2158). That is finding 3 in its never-returns form,
 * the commit after a bulk load in a JVM using virtual threads (report 84; also #1922), whose load
 * transaction runs on rdf4j's own virtual ingest thread. So that mode stopped on finding 3 before
 * step 2 could reach finding 2, which this test asserts, and reads 0 of 3. The twin stops on finding
 * 3 there too; its shutdown is bounded, so the class still ends, with the twin failed.
 */
class LmdbCommitHangTest {

    private static final int MANY = 30_000;
    private static final long STUCK_MS = 15_000;
    private static final long SHUTDOWN_MS = 30_000;
    private static final ValueFactory VF = SimpleValueFactory.getInstance();
    private static final IRI P = VF.createIRI("urn:x:p");
    private static final IRI O = VF.createIRI("urn:x:o");
    private static final IRI A = VF.createIRI("urn:x:a");
    private static final IRI OTHER = VF.createIRI("urn:x:other");

    private static SailRepository store() {
        SailRepository repository = new SailRepository(
                new LmdbStore(new File("target/lmdb-hang/" + UUID.randomUUID())));
        repository.init();
        return repository;
    }

    /** 30,003 statements in one transaction, on the thread that then makes step 1. */
    private static void load(SailRepository repository) {
        try (RepositoryConnection c = repository.getConnection()) {
            c.begin();
            c.add(A, P, O);
            c.add(A, P, OTHER);
            c.add(OTHER, P, O);
            for (int i = 0; i < MANY; i++) {
                c.add(VF.createIRI("urn:x:s" + i), P, O);
            }
            c.commit();
        }
    }

    /** Step 1: one removal whose subject, predicate and object all stay in use. */
    private static void removeOne(SailRepository repository) {
        try (RepositoryConnection c = repository.getConnection()) {
            c.remove(A, P, O);
        }
    }

    /** Step 2: 30,000 removals in one transaction. */
    private static void removeMany(SailRepository repository) {
        try (RepositoryConnection c = repository.getConnection()) {
            c.begin();
            for (int i = 0; i < MANY; i++) {
                c.remove(VF.createIRI("urn:x:s" + i), P, O);
            }
            c.commit();
        }
    }

    @Test
    @Tag("async-finding-1922")
    @EnabledOnOs(value = OS.WINDOWS, disabledReason = "the report saw both orders commit on Linux (finding 2)")
    void commitAfterRemovalsOnTwoThreadsNeverReturns() throws InterruptedException {
        SailRepository repository = store();
        AtomicInteger bodies = new AtomicInteger();
        AtomicReference<Thread> second = new AtomicReference<>();
        AtomicReference<String> phase = new AtomicReference<>("not started");
        AtomicReference<String> stackAtHang = new AtomicReference<>("never sampled");
        Thread watchdog = Thread.ofPlatform().daemon().start(() -> {
            try {
                while (second.get() == null) {
                    Thread.sleep(100);
                }
                Thread.sleep(STUCK_MS);
                stackAtHang.set(phase.get() + "\n" + Arrays.stream(second.get().getStackTrace())
                        .map(String::valueOf).collect(Collectors.joining("\n")));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Throwable thrown = assertThrows(Throwable.class, () ->
                Usefulness.run(config(2, 1).timeoutMs(80_000).build(), () -> {
                    boolean first = bodies.getAndIncrement() == 0;
                    if (first) {
                        phase.set("loading");
                        load(repository);
                        phase.set("step 1");
                        removeOne(repository);
                        phase.set("step 1 committed");
                    }
                    Usefulness.meet(); // step 1 has committed before step 2 begins
                    if (!first) {
                        second.set(Thread.currentThread());
                        phase.set("step 2");
                        removeMany(repository);
                        phase.set("step 2 committed");
                    }
                }));
        // No shutDown: the stuck commit holds the store's branch lock, so it would hang too.
        watchdog.join(STUCK_MS);
        String chain = causeChain(thrown);
        // the library's timeout, or the plain runner's under -Dasyncfindings.mode=plain (#2083)
        assertTrue(chain.contains("Test timed out after") || chain.contains("did not finish in"), chain);
        assertEquals("step 2", phase.get(), "the run timed out, but not in step 2: " + chain);
        String stack = stackAtHang.get();
        assertTrue(stack.contains("mdb_txn_begin") && stack.contains("PersistentSetFactory.ensureResize"), stack);
    }

    @Test
    void bothRemovalsOnOneThreadCommit() throws Throwable {
        SailRepository repository = store();
        AtomicInteger bodies = new AtomicInteger();
        try {
            Usefulness.run(config(2, 1).timeoutMs(75_000).build(), () -> {
                if (bodies.getAndIncrement() == 0) {
                    load(repository);
                    removeOne(repository);
                    removeMany(repository);
                }
                Usefulness.meet();
            });
            try (RepositoryConnection c = repository.getConnection()) {
                assertEquals(2, c.size(), "statements left after removing 30,001 of 30,003");
            }
        } finally {
            // Bounded: where the twin stops on finding 3 (virtual workers, #2158) the shutdown waits for
            // that commit forever, and would keep the test JVM from ever finishing.
            Thread closer = Thread.ofPlatform().daemon().start(repository::shutDown);
            closer.join(SHUTDOWN_MS);
        }
    }
}
