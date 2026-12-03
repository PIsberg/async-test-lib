package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.query.TxnType;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.tdb2.TDB2Factory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight threads add one to a counter and move one unit between two accounts, in a persistent (TDB2)
 * and an in-memory transactional dataset, using a write transaction or a read transaction that is
 * promoted (retrying when the promotion is refused). No increment may be lost, and readers must
 * always see the accounts add up.
 */
class TripleStoreProbeTest {
    static final Property VALUE = ResourceFactory.createProperty("urn:value");
    static final Resource COUNTER = ResourceFactory.createResource("urn:counter"), A = ResourceFactory.createResource("urn:a"), B = ResourceFactory.createResource("urn:b");
    static Dataset[] datasets;
    static final AtomicInteger bodies = new AtomicInteger(), refused = new AtomicInteger(), unbalanced = new AtomicInteger();
    static final AtomicInteger[] increments = {new AtomicInteger(), new AtomicInteger()};

    @BeforeAll
    static void start() throws Exception {
        File directory = Files.createTempDirectory("tdb2").toFile();
        datasets = new Dataset[] {TDB2Factory.connectDataset(directory.getPath()), DatasetFactory.createTxnMem()};
        for (Dataset dataset : datasets) {
            dataset.begin(TxnType.WRITE);
            set(dataset.getDefaultModel(), COUNTER, 0);
            set(dataset.getDefaultModel(), A, 1000);
            set(dataset.getDefaultModel(), B, 1000);
            dataset.commit();
            dataset.end();
        }
    }

    static int get(Model model, Resource subject) {
        var found = model.listObjectsOfProperty(subject, VALUE).toList();
        if (found.size() != 1) throw new AssertionError(subject + " has " + found.size() + " values");
        return found.get(0).asLiteral().getInt();
    }

    static void set(Model model, Resource subject, int value) {
        model.removeAll(subject, VALUE, null);
        model.addLiteral(subject, VALUE, model.createTypedLiteral(value));
    }

    static void change(Model model, int body) {
        set(model, COUNTER, get(model, COUNTER) + 1);
        int amount = body % 2 == 0 ? 1 : -1;
        set(model, A, get(model, A) - amount);
        set(model, B, get(model, B) + amount);
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 300000)
    void transactions() {
        int body = bodies.getAndIncrement(), which = body % 2;
        Dataset dataset = datasets[which];
        boolean promoting = (body / 2) % 2 == 0;
        for (int attempt = 0; ; attempt++) {
            if (attempt > 10_000) throw new AssertionError("never committed");
            dataset.begin(promoting ? TxnType.READ_PROMOTE : TxnType.WRITE);
            try {
                if (promoting) {
                    get(dataset.getDefaultModel(), COUNTER);
                    if (!dataset.promote()) {
                        refused.incrementAndGet();
                        continue;
                    }
                }
                change(dataset.getDefaultModel(), body);
                dataset.commit();
                increments[which].incrementAndGet();
                break;
            } finally {
                dataset.end();
            }
        }
        dataset.begin(TxnType.READ);
        try {
            Model model = dataset.getDefaultModel();
            if (get(model, A) + get(model, B) != 2000) unbalanced.incrementAndGet();
        } finally {
            dataset.end();
        }
    }

    @AfterAll
    static void verify() {
        int[] counted = new int[2], total = new int[2];
        for (int i = 0; i < 2; i++) {
            datasets[i].begin(TxnType.READ);
            counted[i] = get(datasets[i].getDefaultModel(), COUNTER);
            total[i] = get(datasets[i].getDefaultModel(), A) + get(datasets[i].getDefaultModel(), B);
            datasets[i].end();
        }
        String out = "PROBE jena bodies=" + bodies + " tdb2 committed=" + increments[0] + " counted=" + counted[0] + " total=" + total[0]
                + " | memory committed=" + increments[1] + " counted=" + counted[1] + " total=" + total[1]
                + " | promotionsRefused=" + refused + " unbalancedReads=" + unbalanced;
        System.out.println(out);
        assertEquals(increments[0].get(), counted[0], out);
        assertEquals(increments[1].get(), counted[1], out);
        assertEquals(0, unbalanced.get(), out);
    }
}
