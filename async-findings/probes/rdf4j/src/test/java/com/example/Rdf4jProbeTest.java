package com.example;

import static com.example.Db.VF;
import static com.example.Db.iri;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.*;
import java.util.concurrent.atomic.*;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** RDF4J through async-test-lib: SERIALIZABLE claims, single-writer reads, and LmdbStore read-modify-write. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Rdf4jProbeTest {
    static final int THREADS = 8;
    static final int ROUNDS = 100;
    static final IRI OWNER = iri("owner"), COUNTER = iri("counter"), VALUE = iri("value");
    static final Map<String, SailRepository> repos = new LinkedHashMap<>();
    static final AtomicInteger memoryCalls = new AtomicInteger(), twinCalls = new AtomicInteger(), nativeCalls = new AtomicInteger();
    static final AtomicInteger readerSlots = new AtomicInteger(), reads = new AtomicInteger(), twoValues = new AtomicInteger();
    static long written;

    @BeforeAll
    static void open() throws Exception {
        for (String name : new String[] {"memory", "twin", "native", "readers", "lmdb"}) {
            String kind = name.equals("twin") ? "memory" : name.equals("readers") ? "native" : name;
            repos.put(name, Db.open(kind, Db.dir()));
        }
        for (String name : new String[] {"readers", "lmdb"}) {
            try (RepositoryConnection c = repos.get(name).getConnection()) {
                c.add(COUNTER, VALUE, VF.createLiteral(0L));
            }
        }
    }

    @AfterAll
    static void close() {
        // lmdb is left open: after a timeout its threads still hold the store
        repos.forEach((n, r) -> {
            if (!n.equals("lmdb")) r.shutDown();
        });
    }

    /** All threads of a round claim the same new subject: add an owner only when it has none. */
    static void claim(String repo, IRI s) throws Exception {
        Serial.commit(repos.get(repo), IsolationLevels.SERIALIZABLE, c -> {
            if (!c.hasStatement(s, OWNER, null, true)) c.add(s, OWNER, VF.createLiteral(Thread.currentThread().threadId()));
        }, new AtomicInteger(), new java.util.concurrent.ConcurrentHashMap<>());
    }

    static void assertOneOwnerEach(String repo, int names) {
        int doubled = 0;
        try (RepositoryConnection c = repos.get(repo).getConnection()) {
            for (int i = 0; i < names; i++) {
                try (var r = c.getStatements(iri(repo + i), OWNER, null)) {
                    if (r.stream().count() != 1) doubled++;
                }
            }
        }
        System.out.println("RESULT " + repo + ": names=" + names + " without exactly one owner=" + doubled);
        assertEquals(0, doubled, "names without exactly one owner");
    }

    @Order(1)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 120_000)
    void memoryClaim() throws Exception {
        claim("memory", iri("memory" + memoryCalls.getAndIncrement() / THREADS));
    }

    @Order(2)
    @Test
    void memoryClaimHasOneOwnerEach() {
        assertOneOwnerEach("memory", ROUNDS);
    }

    /** Control: the same claims, one thread at a time. */
    @Order(3)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 120_000)
    void twinClaim() throws Exception {
        IRI s = iri("twin" + twinCalls.getAndIncrement() / THREADS);
        synchronized (Rdf4jProbeTest.class) {
            claim("twin", s);
        }
    }

    @Order(4)
    @Test
    void twinClaimHasOneOwnerEach() {
        assertOneOwnerEach("twin", ROUNDS);
    }

    /** Control on 6.1.0: NativeStore rejects the second claim. */
    @Order(5)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 120_000)
    void nativeClaim() throws Exception {
        claim("native", iri("native" + nativeCalls.getAndIncrement() / THREADS));
    }

    @Order(6)
    @Test
    void nativeClaimHasOneOwnerEach() {
        assertOneOwnerEach("native", ROUNDS);
    }

    /** One thread of each round replaces the single value in a transaction; seven read it under SNAPSHOT. */
    @Order(7)
    @AsyncTest(threads = THREADS, invocations = 100, timeoutMs = 300_000)
    void nativeReaders() {
        try (RepositoryConnection c = repos.get("readers").getConnection()) {
            if (readerSlots.getAndIncrement() % THREADS == 0) {
                synchronized (iri("writer").stringValue().intern()) {
                    for (int i = 0; i < 20; i++, written++) {
                        c.begin(IsolationLevels.SNAPSHOT_READ);
                        c.remove(COUNTER, VALUE, VF.createLiteral(written));
                        c.add(COUNTER, VALUE, VF.createLiteral(written + 1));
                        c.commit();
                    }
                }
            } else {
                for (int i = 0; i < 20; i++) {
                    c.begin(IsolationLevels.SNAPSHOT);
                    long n;
                    try (var r = c.getStatements(COUNTER, VALUE, null)) {
                        n = r.stream().count();
                    }
                    c.commit();
                    reads.incrementAndGet();
                    if (n != 1) twoValues.incrementAndGet();
                }
            }
        }
    }

    @Order(8)
    @Test
    void nativeReadersSawOneValue() {
        System.out.println("RESULT readers: reads=" + reads + " that did not see exactly one value=" + twoValues);
        assertEquals(0, twoValues.get(), "SNAPSHOT reads that did not see exactly one value");
    }

    /** SERIALIZABLE increment on LmdbStore, retried until the commit returns. */
    @Order(9)
    @AsyncTest(threads = THREADS, invocations = 50, timeoutMs = 60_000)
    void lmdbIncrement() throws Exception {
        Serial.commit(repos.get("lmdb"), IsolationLevels.SERIALIZABLE, c -> {
            long v = Serial.values(c, COUNTER).get(0);
            c.remove(COUNTER, VALUE, VF.createLiteral(v));
            c.add(COUNTER, VALUE, VF.createLiteral(v + 1));
        }, new AtomicInteger(), new java.util.concurrent.ConcurrentHashMap<>());
    }
}
