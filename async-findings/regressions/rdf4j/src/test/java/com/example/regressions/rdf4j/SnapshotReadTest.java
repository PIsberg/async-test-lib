package com.example.regressions.rdf4j;

// caught-by #1924: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.regressions.rdf4j.Runs.causeChain;
import static com.example.regressions.rdf4j.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse RDF4J 6.1.0 {@code NativeStore}: a reader in a {@code SNAPSHOT} transaction sees the old
 * and the new value of a statement another transaction replaced, remove and add in one commit
 * (async-findings report 84, finding 4, #1924). A snapshot holds the state before that commit or
 * after it, never half of it, so the one value a writer keeps replacing is always exactly one. The
 * cause was not established. The report saw 90 to 211 of 42,095 to 85,114 reads with two values with
 * no transaction and at every isolation level below {@code SERIALIZABLE}, and 20 to 24 of 14,000
 * under {@code @AsyncTest} with the agent off.
 *
 * <p>Each round, one worker replaces the value 50 times, one commit each; seven read it in
 * {@code SNAPSHOT} transactions until the writer is done, and every read must see one value. This
 * allows 400 rounds, and the runner stops at the first failing round. The twin reads in
 * {@code SERIALIZABLE} transactions, where the report saw no read with two values; such a read may
 * fail its commit with a conflict, so it counts only when the commit returns, and the twin must
 * count at least 1,000 (one Windows run counted 18,285 in 100 rounds).
 */
class SnapshotReadTest {

    private static final int THREADS = 8;
    private static final int REPLACEMENTS = 50;
    private static final ValueFactory VF = SimpleValueFactory.getInstance();
    private static final IRI COUNTER = VF.createIRI("urn:x:counter");
    private static final IRI VALUE = VF.createIRI("urn:x:value");

    @TempDir
    Path dir;

    /** Runs the rounds and returns the number of reads checked. */
    private int run(IsolationLevel readLevel, int rounds) throws Throwable {
        SailRepository repository = new SailRepository(new NativeStore(dir.toFile()));
        repository.init();
        try (RepositoryConnection c = repository.getConnection()) {
            c.add(COUNTER, VALUE, VF.createLiteral(0L));
        }
        AtomicInteger bodies = new AtomicInteger();
        AtomicLong written = new AtomicLong();
        AtomicInteger writerDone = new AtomicInteger(-1);
        AtomicInteger checked = new AtomicInteger();
        try {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                try (RepositoryConnection c = repository.getConnection()) {
                    if (body % THREADS == 0) {
                        try {
                            for (int i = 0; i < REPLACEMENTS; i++) {
                                long v = written.getAndIncrement();
                                c.begin(IsolationLevels.SNAPSHOT_READ);
                                c.remove(COUNTER, VALUE, VF.createLiteral(v));
                                c.add(COUNTER, VALUE, VF.createLiteral(v + 1));
                                c.commit();
                            }
                        } finally {
                            writerDone.set(round);
                        }
                    } else {
                        do {
                            List<String> values = new ArrayList<>();
                            c.begin(readLevel);
                            try (var statements = c.getStatements(COUNTER, VALUE, null)) {
                                statements.forEach(s -> values.add(s.getObject().stringValue()));
                            }
                            try {
                                c.commit();
                            } catch (RepositoryException conflict) {
                                c.rollback(); // a SERIALIZABLE read is valid only when its commit returns
                                continue;
                            }
                            if (values.size() != 1) {
                                throw new AssertionError("in round " + round + " a " + readLevel + " read saw "
                                        + values.size() + " values " + values + ", not exactly one");
                            }
                            checked.incrementAndGet();
                        } while (writerDone.get() < round);
                    }
                }
            });
        } finally {
            repository.shutDown();
        }
        return checked.get();
    }

    @Test
    @Tag("async-finding-1924")
    void snapshotReadersSeeTheOldAndTheNewValue() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(IsolationLevels.SNAPSHOT, 400));
        String chain = causeChain(thrown);        assertTrue(chain.contains("read saw 2 values") && chain.contains("not exactly one"), chain);
    }

    @Test
    void serializableReadersSeeOneValue() throws Throwable {
        int reads = run(IsolationLevels.SERIALIZABLE, 100);
        assertTrue(reads >= 1_000, "only " + reads + " SERIALIZABLE reads committed, too few to show the twin read anything");
    }
}
