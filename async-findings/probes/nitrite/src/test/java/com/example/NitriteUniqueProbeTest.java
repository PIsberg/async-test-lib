package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.dizitart.no2.Nitrite;
import org.dizitart.no2.collection.Document;
import org.dizitart.no2.collection.NitriteCollection;
import org.dizitart.no2.exceptions.UniqueConstraintException;
import org.dizitart.no2.filters.FluentFilter;
import org.dizitart.no2.index.IndexOptions;
import org.dizitart.no2.index.IndexType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A unique index under concurrent inserts: of the threads that insert one e-mail address at once,
 * exactly one succeeds, the collection holds one document per address, and the index finds it.
 */
class NitriteUniqueProbeTest {
    static final int THREADS = 8;
    static Nitrite db;
    static NitriteCollection users;

    @BeforeAll
    static void start() {
        db = Nitrite.builder().openOrCreate();
        users = db.getCollection("users");
        users.createIndex(IndexOptions.indexOptions(IndexType.UNIQUE), "email");
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger accepted = new AtomicInteger();
    final AtomicInteger refused = new AtomicInteger();
    final Map<String, AtomicInteger> winners = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    @AfterEach
    void check() {
        Set<String> seen = new HashSet<>();
        int docs = 0, duplicated = 0, notIndexed = 0;
        for (Document d : users.find()) {
            docs++;
            if (!seen.add(d.get("email", String.class))) duplicated++;
        }
        for (String email : winners.keySet()) {
            if (users.find(FluentFilter.where("email").eq(email)).size() != 1) notIndexed++;
        }
        long doubleWins = winners.values().stream().filter(v -> v.get() > 1).count();
        System.out.println("PROBE bodies=" + bodies + " accepted=" + accepted + " refused=" + refused + " documents=" + docs
                + " duplicatedEmails=" + duplicated + " addressesWithSeveralWinners=" + doubleWins + " indexMisses=" + notIndexed + " failures=" + failures);
        assertEquals(0, duplicated, "the unique index let a duplicate in");
        assertEquals(0, doubleWins, "two inserts of one address both succeeded");
        assertEquals(accepted.get(), docs, "an accepted insert is not there");
        assertEquals(0, notIndexed, "the index does not find exactly one document");
        assertEquals(Map.of().toString(), failures.toString());
    }

    @AsyncTest(threads = THREADS, invocations = 100, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        String email = "user" + (n / THREADS) + "@example.org";
        try {
            users.insert(Document.createDocument("email", email).put("by", n));
            accepted.incrementAndGet();
            winners.computeIfAbsent(email, k -> new AtomicInteger()).incrementAndGet();
        } catch (UniqueConstraintException e) {
            refused.incrementAndGet();
        } catch (Throwable t) {
            if (failures.computeIfAbsent(t.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet() < 3) t.printStackTrace(System.out);
        }
    }
}
