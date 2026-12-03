import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.RID;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;

/**
 * Two transactions on embedded ArcadeDB meet on one vertex or record. No async-test-lib, no agent.
 *
 * Arguments: "edge-in" (one adds an edge to B while the other deletes B), "edge-out" (adds an edge
 * from A while the other deletes A) or "index" (one changes an indexed property while the other
 * deletes the record), then "together" or "one-after-the-other" (control).
 */
public class DeleteRace {
    public static void main(String[] args) throws Exception {
        String scenario = args[0];
        boolean together = args[1].equals("together");
        File directory = Files.createTempDirectory("arcade").toFile();
        Database db = new DatabaseFactory(new File(directory, "db").getPath()).create();
        db.getSchema().createVertexType("Node");
        db.getSchema().createEdgeType("Link");
        var item = db.getSchema().createDocumentType("Item");
        item.createProperty("k", Type.INTEGER);
        item.createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "k");

        int trials = 2000, bothCommitted = 0, broken = 0;
        Map<String, Integer> errors = new ConcurrentHashMap<>();
        String example = "";
        for (int trial = 0; trial < trials; trial++) {
            int n = trial;
            RID[] rid = new RID[2];
            db.transaction(() -> {
                if (scenario.equals("index")) rid[0] = db.newDocument("Item").set("k", n).save().getIdentity();
                else {
                    rid[0] = db.newVertex("Node").set("n", n).save().getIdentity();
                    rid[1] = db.newVertex("Node").set("n", n).save().getIdentity();
                }
            });
            Runnable change = () -> {
                if (scenario.equals("index")) rid[0].asDocument(true).modify().set("k", n + 1_000_000).save();
                else rid[0].asVertex(true).modify().newEdge("Link", rid[1].asVertex(true));
            };
            Runnable delete = () -> {
                if (scenario.equals("index")) rid[0].asDocument(true).delete();
                else rid[scenario.equals("edge-in") ? 1 : 0].asVertex(true).delete();
            };
            CyclicBarrier barrier = new CyclicBarrier(2);
            boolean[] committed = new boolean[2];
            Thread[] threads = new Thread[2];
            Runnable[] work = {change, delete};
            for (int i = 0; i < 2; i++) {
                int slot = i;
                long lag = together ? ThreadLocalRandom.current().nextLong(300_000) : 0;
                threads[i] = new Thread(() -> {
                    try {
                        if (together) {
                            barrier.await();
                            LockSupport.parkNanos(lag);
                        }
                        db.transaction(work[slot]::run, false, 20);
                        committed[slot] = true;
                    } catch (Exception e) {
                        errors.merge(slot + " " + e.getClass().getSimpleName(), 1, Integer::sum);
                    }
                });
                threads[i].start();
                if (!together) threads[i].join();
            }
            for (Thread thread : threads) thread.join();
            if (committed[0] && committed[1]) bothCommitted++;

            String[] wrong = {null};
            db.transaction(() -> {
                if (scenario.equals("index")) {
                    for (int key : new int[] {n, n + 1_000_000}) {
                        var cursor = db.lookupByKey("Item", "k", key);
                        while (cursor.hasNext()) {
                            try {
                                var found = cursor.next().asDocument(true);
                                if (found.getInteger("k") != key) wrong[0] = "index key " + key + " returns record with k=" + found.getInteger("k");
                            } catch (Exception e) {
                                wrong[0] = "index key " + key + " points at: " + e.getClass().getSimpleName();
                            }
                        }
                    }
                } else {
                    int survivor = scenario.equals("edge-in") ? 0 : 1;
                    try {
                        Vertex vertex = rid[survivor].asVertex(true);
                        for (Edge edge : vertex.getEdges(Vertex.DIRECTION.BOTH)) {
                            edge.getOutVertex().asVertex(true).get("n");
                            edge.getInVertex().asVertex(true).get("n");
                        }
                    } catch (Exception e) {
                        wrong[0] = "edge from the surviving vertex: " + e.getClass().getSimpleName() + " " + e.getMessage();
                    }
                }
            });
            if (wrong[0] != null) {
                broken++;
                example = wrong[0];
            }
        }
        long links = db.countType("Link", false);
        System.out.println("RESULT " + scenario + " " + args[1] + " trials=" + trials + " bothCommitted=" + bothCommitted + " broken=" + broken
                + " linkRecordsLeft=" + links + " errors=" + errors + (broken > 0 ? " example=" + example : ""));
        var check = db.command("sql", "check database").next();
        StringBuilder found = new StringBuilder("CHECK");
        for (String name : check.getPropertyNames()) {
            Object value = check.getProperty(name);
            if (value instanceof Number number && number.longValue() != 0 && !name.startsWith("total") && !name.startsWith("page") && !name.startsWith("avg")) found.append(' ').append(name).append('=').append(value);
            if (value instanceof java.util.Collection<?> list && !list.isEmpty()) found.append(' ').append(name).append('=').append(list.size());
        }
        System.out.println(found);
        db.close();
        System.exit(0);
    }
}
