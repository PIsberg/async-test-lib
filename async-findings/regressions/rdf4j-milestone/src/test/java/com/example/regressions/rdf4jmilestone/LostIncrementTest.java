package com.example.regressions.rdf4jmilestone;

// caught-by #1925: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.NotifyingSail;
import org.eclipse.rdf4j.sail.lmdb.LmdbStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.regressions.rdf4jmilestone.Runs.causeChain;
import static com.example.regressions.rdf4jmilestone.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse RDF4J 6.2.0-M4, a pre-release on Maven Central, {@code NativeStore} and {@code LmdbStore}:
 * {@code SERIALIZABLE} read-modify-write increments of one counter lose updates, so the counter
 * ends below the number of commits that returned (async-findings report 84, finding 5, #1925).
 * Two transactions that read the same value and both write it plus one cannot both commit in any
 * serial order. 6.1.0 kept every increment on {@code NativeStore}; the 6.2.0 pre-releases lose
 * them there from M2 on, and on {@code LmdbStore} in M4 and the 2026-12-04 snapshot. The cause was
 * not established. The report saw the
 * counter end at 260 to 366 of 400 on {@code NativeStore} and 339 to 358 of 400 on
 * {@code LmdbStore}, reading with {@code getStatements}.
 *
 * <p>Each round, eight workers increment the counter once in a {@code SERIALIZABLE} transaction,
 * run again when it throws; after the round the counter must equal the commits that returned.
 * This allows 200 rounds, and the runner stops at the first failing round. The twins make the same
 * increments one at a time, under a lock.
 */
class LostIncrementTest {

    private static final int THREADS = 8;
    private static final ValueFactory VF = SimpleValueFactory.getInstance();
    private static final IRI COUNTER = VF.createIRI("urn:x:counter");
    private static final IRI VALUE = VF.createIRI("urn:x:value");

    @TempDir
    Path dir;

    private static List<Long> values(RepositoryConnection c) {
        List<Long> out = new ArrayList<>();
        try (var statements = c.getStatements(COUNTER, VALUE, null)) {
            statements.forEach(s -> out.add(((Literal) s.getObject()).longValue()));
        }
        return out;
    }

    private static void run(NotifyingSail store, boolean serialized, int rounds) throws Throwable {
        SailRepository repository = new SailRepository(store);
        repository.init();
        try (RepositoryConnection c = repository.getConnection()) {
            c.add(COUNTER, VALUE, VF.createLiteral(0L));
        }
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger committed = new AtomicInteger();
        Lock lock = new ReentrantLock();
        try {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                if (serialized) {
                    lock.lock();
                }
                try {
                    Runs.commit(repository, IsolationLevels.SERIALIZABLE, c -> {
                        long v = values(c).get(0);
                        c.remove(COUNTER, VALUE, VF.createLiteral(v));
                        c.add(COUNTER, VALUE, VF.createLiteral(v + 1));
                    });
                } finally {
                    if (serialized) {
                        lock.unlock();
                    }
                }
                committed.incrementAndGet();
                Usefulness.meet(); // every increment of the round has committed
                if (body % THREADS == 0) {
                    List<Long> counter;
                    try (RepositoryConnection c = repository.getConnection()) {
                        counter = values(c);
                    }
                    if (!counter.equals(List.of((long) committed.get()))) {
                        throw new AssertionError("after round " + body / THREADS + " " + committed.get()
                                + " increments committed but the counter holds " + counter);
                    }
                }
            });
        } finally {
            repository.shutDown();
        }
    }

    private static void assertLost(Throwable thrown) {
        String chain = causeChain(thrown);
        assertTrue(chain.contains("increments committed but the counter holds"), chain);
    }

    @Test
    @Tag("async-finding-1925")
    void nativeStoreLosesSerializableIncrements() {
        assertLost(assertThrows(Throwable.class, () -> run(new NativeStore(dir.toFile()), false, 200)));
    }

    @Test
    void nativeStoreIncrementsOneAtATimeAllCount() throws Throwable {
        run(new NativeStore(dir.toFile()), true, 50);
    }

    @Test
    @Tag("async-finding-1925")
    void lmdbStoreLosesSerializableIncrements() {
        assertLost(assertThrows(Throwable.class, () -> run(new LmdbStore(dir.toFile()), false, 200)));
    }

    @Test
    void lmdbStoreIncrementsOneAtATimeAllCount() throws Throwable {
        run(new LmdbStore(dir.toFile()), true, 50);
    }
}
