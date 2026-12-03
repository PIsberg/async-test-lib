import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Creates an index while other threads insert, update and delete, then compares the index with the
 * records and the cached record count with a scan. No async-test-lib, no agent.
 *
 * Arguments: "during" or "after" (control: the writers finish first).
 */
public class IndexWhileWriting {
    public static void main(String[] args) throws Exception {
        boolean during = args[0].equals("during");
        int trials = 10, missing = 0, stale = 0, wrongCount = 0, buildFailed = 0;
        long writes = 0;
        Map<String, Integer> errors = new ConcurrentHashMap<>();
        for (int trial = 0; trial < trials; trial++) {
            File directory = Files.createTempDirectory("arcade").toFile();
            Database db = new DatabaseFactory(new File(directory, "db").getPath()).create();
            var item = db.getSchema().createDocumentType("Item", 4);
            item.createProperty("k", Type.INTEGER);
            db.transaction(() -> {
                for (int i = 0; i < 20_000; i++) db.newDocument("Item").set("k", i).save();
            });
            AtomicInteger next = new AtomicInteger(20_000), done = new AtomicInteger();
            boolean[] stop = {false};
            Thread[] writers = new Thread[4];
            for (int w = 0; w < writers.length; w++) {
                int writer = w;
                writers[w] = new Thread(() -> {
                    for (int round = 0; round < 300; round++) {
                        try {
                            int fresh = next.getAndIncrement(), victim = writer + 4 * round, moved = 10_000 + writer + 4 * round;
                            db.transaction(() -> {
                                db.newDocument("Item").set("k", fresh).save();
                                var delete = db.query("sql", "select from Item where k = ?", victim);
                                if (delete.hasNext()) delete.next().getRecord().get().asDocument().delete();
                                var update = db.query("sql", "select from Item where k = ?", moved);
                                if (update.hasNext()) update.next().getRecord().get().asDocument().modify().set("k", moved + 1_000_000).save();
                            }, false, 50);
                            done.incrementAndGet();
                        } catch (Exception e) {
                            errors.merge("write " + e.getClass().getSimpleName(), 1, Integer::sum);
                        }
                    }
                });
                writers[w].start();
            }
            if (!during) for (Thread t : writers) t.join();
            else Thread.sleep(100);
            boolean built = false;
            try {
                item.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "k");
                built = true;
            } catch (Exception e) {
                errors.merge("index " + e.getClass().getSimpleName(), 1, Integer::sum);
                buildFailed++;
            }
            for (Thread t : writers) t.join();
            writes += done.get();
            if (built) {
                int[] found = new int[3];
                db.transaction(() -> {
                    Map<Integer, Integer> keys = new HashMap<>();
                    db.iterateType("Item", false).forEachRemaining(r -> keys.merge(r.asDocument().getInteger("k"), 1, Integer::sum));
                    long records = keys.values().stream().mapToLong(Integer::longValue).sum();
                    for (int key : keys.keySet()) if (!db.lookupByKey("Item", "k", key).hasNext()) found[0]++;
                    long indexed = db.getSchema().getType("Item").getAllIndexes(false).iterator().next().countEntries();
                    if (indexed > records) found[1] += (int) (indexed - records);
                    if (db.countType("Item", false) != records) found[2]++;
                });
                missing += found[0];
                stale += found[1];
                wrongCount += found[2];
            }
            db.close();
        }
        System.out.println("RESULT " + args[0] + " trials=" + trials + " writeTransactions=" + writes + " keysMissingFromIndex=" + missing
                + " extraIndexEntries=" + stale + " trialsWithWrongCount=" + wrongCount + " indexBuildFailed=" + buildFailed + " errors=" + errors);
        System.exit(0);
    }
}
