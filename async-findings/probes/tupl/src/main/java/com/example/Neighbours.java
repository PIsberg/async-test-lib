package com.example;

import java.nio.file.*;
import java.util.*;
import org.cojen.tupl.*;

/**
 * One thread. 21 records of 100 bytes around one large one. The large record goes through the rolled back transaction of
 * Undone. Then ordinary committed writes follow: the large key is deleted, and new records are stored next to it. After
 * each step the 20 other records, which no write ever names again, are compared with what was stored.
 */
public final class Neighbours {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("tuplneighbours");
        var config = new DatabaseConfig().baseFile(dir.resolve("db").toFile()).durabilityMode(DurabilityMode.SYNC);
        Database db = Database.open(config);
        Index ix = db.openIndex("ix");
        var others = new TreeMap<String, byte[]>();
        // stored in descending order, the large key in the middle of them
        for (int i = 20; i >= 0; i--) {
            if (i == 10) {
                ix.store(null, "k10".getBytes(), new byte[35_315]);
                continue;
            }
            var v = new byte[100];
            Arrays.fill(v, (byte) ('a' + i));
            others.put(String.format("k%02d", i), v);
            ix.store(null, String.format("k%02d", i).getBytes(), v);
        }
        Transaction txn = db.newTransaction();
        ix.store(txn, "k10".getBytes(), new byte[57]);
        ix.delete(txn, "k10".getBytes());
        txn.reset();
        report("after the rollback", ix, db, others);
        try {
            ix.delete(null, "k10".getBytes());
            report("after deleting k10", ix, db, others);
            for (int i = 0; i < 8; i++) {
                var v = new byte[121];
                Arrays.fill(v, (byte) '!');
                ix.store(null, ("k10-" + i).getBytes(), v);
                report("after storing k10-" + i, ix, db, others);
            }
            db.checkpoint();
            db.close();
            db = Database.open(config);
            report("after checkpoint, close and open", db.openIndex("ix"), db, others);
        } catch (Throwable e) {
            System.out.println("RESULT threw " + e);
        }
        System.exit(0);
    }

    static void report(String when, Index ix, Database db, Map<String, byte[]> others) throws Exception {
        var wrong = new ArrayList<String>();
        for (var e : others.entrySet()) {
            byte[] found;
            try {
                found = ix.load(null, e.getKey().getBytes());
            } catch (Throwable t) {
                wrong.add(e.getKey() + " load threw " + t.getClass().getSimpleName());
                continue;
            }
            if (!Arrays.equals(found, e.getValue())) wrong.add(e.getKey() + (found == null ? " missing" : " changed, " + found.length + " bytes"));
        }
        System.out.println("RESULT " + when + ": " + wrong.size() + " of 20 untouched records wrong " + wrong.stream().limit(3).toList()
                + ", verify() " + db.verify(null, 1));
    }
}
