package com.example.regressions.rdf4j;

// caught-by #1923: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.regressions.rdf4j.Runs.causeChain;
import static com.example.regressions.rdf4j.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse RDF4J 6.1.0 {@code MemoryStore}: two {@code SERIALIZABLE} transactions that each check a
 * name has no owner and then add one both commit, so the name ends with two owners
 * (async-findings report 84, finding 4, #1923). {@code SERIALIZABLE} promises the result of some
 * serial order, and in every serial order the second transaction sees the first owner and adds
 * nothing. The cause was not established. The report saw 12 to 18 of 50 names with more than one
 * owner through {@code hasStatement}, and 52 to 57 of 100 under {@code @AsyncTest} with the agent off.
 *
 * <p>Each round, eight workers claim the same new name in a {@code SERIALIZABLE} transaction, run
 * again when it throws; after the round the name must have exactly one owner. This allows 200
 * rounds, and the runner stops at the first failing round. The twin makes the same claims one at a
 * time, under a lock.
 */
class SerializableClaimTest {

    private static final int THREADS = 8;
    private static final ValueFactory VF = SimpleValueFactory.getInstance();
    private static final IRI OWNER = VF.createIRI("urn:x:owner");

    private static void run(boolean serialized, int rounds) throws Throwable {
        SailRepository repository = new SailRepository(new MemoryStore());
        repository.init();
        AtomicInteger bodies = new AtomicInteger();
        Lock lock = new ReentrantLock();
        try {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                int me = body % THREADS;
                IRI name = VF.createIRI("urn:x:name" + round);
                if (serialized) {
                    lock.lock();
                }
                try {
                    Runs.commit(repository, IsolationLevels.SERIALIZABLE, c -> {
                        if (!c.hasStatement(name, OWNER, null, true)) {
                            c.add(name, OWNER, VF.createLiteral(me));
                        }
                    });
                } finally {
                    if (serialized) {
                        lock.unlock();
                    }
                }
                Usefulness.meet(); // every claim of the round has committed
                if (me == 0) {
                    List<String> owners = new ArrayList<>();
                    try (RepositoryConnection c = repository.getConnection();
                         var statements = c.getStatements(name, OWNER, null)) {
                        statements.forEach(s -> owners.add(s.getObject().stringValue()));
                    }
                    if (owners.size() != 1) {
                        throw new AssertionError("in round " + round + " the name has " + owners.size()
                                + " owners, workers " + owners + ", not exactly one");
                    }
                }
            });
        } finally {
            repository.shutDown();
        }
    }

    @Test
    @Tag("async-finding-1923")
    void serializableClaimsOfOneNameBothCommit() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 200));
        String chain = causeChain(thrown);        assertTrue(chain.contains("the name has") && chain.contains("not exactly one")
                && !chain.contains("the name has 0 owners"), chain);
    }

    @Test
    void claimsOneAtATimeLeaveOneOwner() throws Throwable {
        run(true, 100);
    }
}
