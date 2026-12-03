import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.async.AsyncResultsetCallback;
import com.arcadedb.query.sql.executor.ResultSet;
import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 4000 asynchronous "n = n + 1" commands on one record: the count plus the errors reported must add
 * up. No async-test-lib, no agent.
 */
public class AsyncCounter {
    public static void main(String[] args) throws Exception {
        File directory = Files.createTempDirectory("arcade").toFile();
        Database db = new DatabaseFactory(new File(directory, "db").getPath()).create();
        db.getSchema().createDocumentType("Counter");
        db.transaction(() -> db.newDocument("Counter").set("n", 0).save());
        db.async().setParallelLevel(4);
        AtomicInteger ok = new AtomicInteger(), failed = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentHashMap<>();
        for (int i = 0; i < 4000; i++) db.async().command("sql", "update Counter set n = n + 1", new AsyncResultsetCallback() {
            @Override
            public void onComplete(ResultSet result) {
                ok.incrementAndGet();
            }

            @Override
            public void onError(Exception e) {
                failed.incrementAndGet();
                errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
            }
        });
        db.async().waitCompletion();
        int[] n = new int[1];
        db.transaction(() -> n[0] = db.iterateType("Counter", false).next().asDocument().getInteger("n"));
        System.out.println("RESULT async submitted=4000 reportedOk=" + ok + " reportedFailed=" + failed + " counter=" + n[0] + " silentlyLost=" + (ok.get() - n[0]) + " errors=" + errors);
        db.close();
        System.exit(0);
    }
}
