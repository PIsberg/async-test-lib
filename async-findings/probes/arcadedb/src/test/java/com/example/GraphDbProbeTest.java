package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.graph.Vertex;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import java.io.File;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;

/**
 * Embedded ArcadeDB under eight threads, every write in a transaction with retries. Invariants:
 * increments are not lost, transfers keep the total, a unique index holds one record per key, and
 * every committed edge is reachable from both ends.
 */
class GraphDbProbeTest {
    static Database db;
    static final int ACCOUNTS = 4;
    static final AtomicInteger bodies = new AtomicInteger(), increments = new AtomicInteger(), edges = new AtomicInteger(),
            inserted = new AtomicInteger(), duplicates = new AtomicInteger(), gaveUp = new AtomicInteger();
    static final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        File directory = Files.createTempDirectory("arcade").toFile();
        db = new DatabaseFactory(new File(directory, "db").getPath()).create();
        var account = db.getSchema().createDocumentType("Account");
        account.createProperty("id", Type.INTEGER);
        account.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "id");
        var key = db.getSchema().createDocumentType("Key");
        key.createProperty("k", Type.INTEGER);
        key.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "k");
        var hub = db.getSchema().createVertexType("Hub");
        hub.createProperty("id", Type.INTEGER);
        hub.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "id");
        db.getSchema().createVertexType("Leaf");
        db.getSchema().createEdgeType("Has");
        db.transaction(() -> {
            for (int i = 0; i < ACCOUNTS; i++) db.newDocument("Account").set("id", i).set("balance", 1000).set("n", 0).save();
            db.newVertex("Hub").set("id", 0).save();
        });
    }

    static MutableDocument account(int id) {
        return db.lookupByKey("Account", "id", id).next().asDocument().modify();
    }

    static Vertex hub() {
        return db.lookupByKey("Hub", "id", 0).next().asVertex();
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 300000)
    void writes() {
        int body = bodies.getAndIncrement();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int from = random.nextInt(ACCOUNTS), to = (from + 1 + random.nextInt(ACCOUNTS - 1)) % ACCOUNTS;
        run("transfer", () -> db.transaction(() -> {
            MutableDocument a = account(from), b = account(to);
            a.set("balance", a.getInteger("balance") - 1).set("n", a.getInteger("n") + 1).save();
            b.set("balance", b.getInteger("balance") + 1).save();
        }, false, 200), increments);
        run("insert", () -> db.transaction(() -> {
            if (!db.lookupByKey("Key", "k", body / 4).hasNext()) db.newDocument("Key").set("k", body / 4).save();
        }, false, 200), inserted);
        run("edge", () -> db.transaction(() -> {
            var leaf = db.newVertex("Leaf").set("body", body).save();
            hub().modify().newEdge("Has", leaf);
        }, false, 200), edges);
    }

    static void run(String what, Runnable transaction, AtomicInteger succeeded) {
        try {
            transaction.run();
            succeeded.incrementAndGet();
        } catch (DuplicatedKeyException e) {
            duplicates.incrementAndGet();
        } catch (RuntimeException e) {
            failures.computeIfAbsent(what + " " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("#\\d+:\\d+", "#r").replaceAll("\\d+", "N"), k -> new AtomicInteger()).incrementAndGet();
        }
    }

    @AfterAll
    static void verify() {
        long[] r = new long[8];
        db.transaction(() -> {
            for (int i = 0; i < ACCOUNTS; i++) {
                var a = account(i);
                r[0] += a.getInteger("balance");
                r[1] += a.getInteger("n");
            }
            Map<Integer, Integer> keys = new ConcurrentHashMap<>();
            db.iterateType("Key", false).forEachRemaining(rec -> keys.merge(rec.asDocument().getInteger("k"), 1, Integer::sum));
            r[2] = keys.size();
            r[3] = keys.values().stream().filter(n -> n > 1).count();
            for (Iterator<?> it = hub().getVertices(Vertex.DIRECTION.OUT, "Has").iterator(); it.hasNext(); it.next()) r[4]++;
            r[5] = db.countType("Has", false);
            r[6] = db.countType("Leaf", false);
            db.iterateType("Leaf", false).forEachRemaining(rec -> {
                if (!rec.asVertex().getVertices(Vertex.DIRECTION.IN, "Has").iterator().hasNext()) r[7]++;
            });
        });
        String out = "PROBE arcadedb bodies=" + bodies + " | transfers=" + increments + " counted=" + r[1] + " total=" + r[0]
                + " | keys=" + r[2] + " duplicatedKeys=" + r[3] + " duplicateRefusals=" + duplicates
                + " | edgeTx=" + edges + " fromHub=" + r[4] + " edgeRecords=" + r[5] + " leaves=" + r[6] + " leavesWithoutEdge=" + r[7]
                + " | failures=" + failures;
        System.out.println(out);
        db.close();
        assertEquals(increments.get(), r[1], out);
        assertEquals(ACCOUNTS * 1000L, r[0], out);
        assertEquals(0, r[3], out);
        assertEquals(edges.get(), r[4], out);
        assertEquals(edges.get(), r[6], out);
        assertEquals(0, r[7], out);
    }
}
