package com.example;

import java.nio.file.Files;
import java.nio.file.Path;
import org.neo4j.dbms.api.*;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.TransientFailureException;

/** Embedded Neo4j helper. */
public class Db {
    public static DatabaseManagementService dbms;
    public static GraphDatabaseService db;
    public static Path home;
    public static void start() throws Exception {
        home = Files.createTempDirectory("n4j");
        dbms = new DatabaseManagementServiceBuilder(home).build();
        db = dbms.database("neo4j");
    }
    public static void stop() { if (dbms != null) dbms.shutdown(); }

    /** Lost-update probe: threads increment one node property in transactions, retrying on deadlock. */
    public static void main(String[] a) throws Exception {
        start();
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 500);
        try (Transaction tx = db.beginTx()) { tx.createNode(Label.label("C")).setProperty("n", 0L); tx.commit(); }
        var ts = new Thread[threads];
        var retries = new java.util.concurrent.atomic.AtomicLong();
        for (int t = 0; t < threads; t++) { ts[t] = new Thread(() -> { for (int i = 0; i < per; i++) {
            while (true) { try (Transaction tx = db.beginTx()) {
                var n = tx.findNodes(Label.label("C")).next();
                tx.acquireWriteLock(n);
                n.setProperty("n", (Long) n.getProperty("n") + 1); tx.commit(); break; }
              catch (TransientFailureException e) { retries.incrementAndGet(); } }
        } }); ts[t].start(); }
        for (var t : ts) t.join();
        try (Transaction tx = db.beginTx()) { System.out.println("expected=" + (long) threads * per + " got=" + tx.findNodes(Label.label("C")).next().getProperty("n") + " retries=" + retries); }
        stop();
    }
}
