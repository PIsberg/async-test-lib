package com.example;

import java.nio.file.*;
import java.util.*;
import org.cojen.tupl.*;

/**
 * One thread. A record holds a large value. A transaction stores a short value under the same key, deletes the record,
 * and is rolled back, so the record must hold the large value again. Tried with a new record for every short length from
 * 1 to 200; each record that does not is reported. Then the database is checkpointed, closed, reopened and read again.
 * -Dpage=4096 is the page size.
 */
public final class Undone {
    public static void main(String[] args) throws Exception {
        for (int large : new int[] {8_192, 35_315, 81_920, 4_194_304}) {
            Path dir = Files.createTempDirectory("tuplundone");
            var config = new DatabaseConfig().baseFile(dir.resolve("db").toFile()).durabilityMode(DurabilityMode.SYNC)
                    .pageSize(Integer.getInteger("page", 4096));
            Database db = Database.open(config);
            Index ix = db.openIndex("ix");
            var original = new byte[large];
            for (int i = 0; i < large; i++) original[i] = (byte) ('A' + i % 26);
            var changed = new ArrayList<Integer>();
            for (int length = 1; length <= 200; length++) {
                ix.store(null, key(length), original);
                Transaction txn = db.newTransaction();
                ix.store(txn, key(length), new byte[length]);
                ix.delete(txn, key(length));
                txn.reset(); // rolled back
                byte[] found = ix.load(null, key(length));
                if (!Arrays.equals(found, original)) {
                    changed.add(length);
                    System.out.println("RESULT large value of " + large + " bytes, short value of " + length + " bytes, rolled back: the record is now "
                            + (found == null ? "missing" : found.length + " bytes, starting " + Arrays.toString(Arrays.copyOf(found, 8))));
                }
            }
            boolean verified = db.verify(null, 1);
            db.checkpoint();
            db.close();
            try (Database again = Database.open(config)) {
                int still = 0;
                for (int length : changed) {
                    if (!Arrays.equals(again.openIndex("ix").load(null, key(length)), original)) still++;
                }
                System.out.println("RESULT large value of " + large + " bytes: " + changed.size() + " of 200 records wrong after their rollback, " + still
                        + " still wrong after close and open; verify() " + verified + ", then " + again.verify(null, 1));
            }
        }
        System.exit(0);
    }

    static byte[] key(int length) {
        return String.format("k%05d", length).getBytes();
    }
}
