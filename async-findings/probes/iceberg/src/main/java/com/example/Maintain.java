package com.example;

import java.util.*;
import java.util.concurrent.*;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.apache.iceberg.*;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.jdbc.JdbcCatalog;

/**
 * A rollback to the previous snapshot races the expiry of that snapshot, and two-step transactions race each
 * other. Nothing a remaining snapshot refers to may have been handed to delete.
 */
public final class Maintain {
    public static void main(String[] args) throws Exception {
        String db = args[0];
        int rounds = Integer.parseInt(args[1]);
        EmbeddedPostgres pg = db.equals("pg") ? EmbeddedPostgres.start() : null;
        String url = pg != null ? pg.getJdbcUrl("postgres", "postgres") : "jdbc:h2:mem:m" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        String user = pg != null ? "postgres" : "sa";
        String warehouse = "mem:/wh" + System.nanoTime();
        JdbcCatalog a = Lake.catalog(url, user, warehouse), b = Lake.catalog(url, user, warehouse);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Map<String, Integer> errors = new TreeMap<>();
        int currentFileDeleted = 0, unreadable = 0, rolledBack = 0, expired = 0, txnLost = 0, txnHalf = 0;
        for (int i = 0; i < rounds; i++) {
            TableIdentifier id = Lake.create(a, "t" + i, 100);
            Table t = a.loadTable(id);
            t.newFastAppend().appendFile(Lake.file("old" + i)).commit();
            long first = t.currentSnapshot().snapshotId();
            t.newOverwrite().deleteFile(Lake.file("old" + i)).addFile(Lake.file("new" + i)).commit();
            Set<String> deleted = ConcurrentHashMap.newKeySet();
            Table ta = a.loadTable(id), tb = b.loadTable(id);
            long cutoff = System.currentTimeMillis() + 60_000;
            boolean[] did = new boolean[2];
            Plain.burst(pool, 2, errors, n -> {
                if (n == 0) {
                    ta.manageSnapshots().rollbackTo(first).commit();
                    did[0] = true;
                } else {
                    tb.expireSnapshots().expireOlderThan(cutoff).retainLast(1).deleteWith(deleted::add).commit();
                    did[1] = true;
                }
            });
            if (did[0]) rolledBack++;
            if (did[1]) expired++;
            Table end = a.loadTable(id);
            end.refresh();
            try {
                for (Snapshot s : end.snapshots()) {
                    if (deleted.contains(s.manifestListLocation())) currentFileDeleted++;
                    for (var task : end.newScan().useSnapshot(s.snapshotId()).planFiles()) {
                        if (deleted.contains(task.file().location().toString())) currentFileDeleted++;
                    }
                }
            } catch (RuntimeException e) {
                unreadable++;
            }
            // two transactions of two appends each: all or nothing, and every acknowledged one stays
            String r = "x" + i;
            boolean[] ok = new boolean[2];
            Plain.burst(pool, 2, errors, n -> {
                Table table = (n == 0 ? a : b).loadTable(id);
                Transaction tx = table.newTransaction();
                tx.newAppend().appendFile(Lake.file(r + "-" + n + "-1")).commit();
                tx.newFastAppend().appendFile(Lake.file(r + "-" + n + "-2")).commit();
                tx.commitTransaction();
                ok[n] = true;
            });
            List<String> files = Lake.files(a.loadTable(id));
            for (int n = 0; n < 2; n++) {
                int p = n;
                long present = files.stream().filter(f -> f.contains("/" + r + "-" + p + "-")).count();
                if (ok[n] && present != 2) txnLost++;
                if (!ok[n] && present != 0) txnHalf++;
            }
        }
        System.out.println("RESULT " + db + " rounds=" + rounds + " rollbackOk=" + rolledBack + " expireOk=" + expired
                + " referencedFilesHandedToDelete=" + currentFileDeleted + " unreadableAfter=" + unreadable
                + " ackedTransactionsIncomplete=" + txnLost + " failedTransactionsPartlyVisible=" + txnHalf + " errors=" + errors);
        pool.shutdown();
        if (pg != null) pg.close();
        System.exit(0);
    }
}
