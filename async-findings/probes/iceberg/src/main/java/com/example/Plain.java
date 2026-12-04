package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.apache.iceberg.*;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.*;
import org.apache.iceberg.jdbc.JdbcCatalog;

/** N writers commit to one JDBC catalog table at once. mode: own (a catalog and handle each) or shared. */
public final class Plain {
    public static void main(String[] args) throws Exception {
        String db = args[0], mode = args[1];
        int n = Integer.parseInt(args[2]), rounds = Integer.parseInt(args[3]);
        EmbeddedPostgres pg = db.equals("pg") ? EmbeddedPostgres.start() : null;
        String url = pg != null ? pg.getJdbcUrl("postgres", "postgres") : "jdbc:h2:mem:l" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        String user = pg != null ? "postgres" : "sa";
        String warehouse = "mem:/wh" + System.nanoTime();
        JdbcCatalog main = Lake.catalog(url, user, warehouse);
        List<JdbcCatalog> own = new ArrayList<>();
        for (int t = 0; t < n; t++) own.add(Lake.catalog(url, user, warehouse));
        ExecutorService pool = Executors.newFixedThreadPool(n);

        int lostAppend = 0, phantom = 0, doubleRewrite = 0, lostProp = 0, createdTwice = 0, refused = 0, unknown = 0;
        Map<String, Integer> errors = new TreeMap<>();
        for (int i = 0; i < rounds; i++) {
            TableIdentifier id = Lake.create(main, "t" + i, 100);
            main.loadTable(id).newFastAppend().appendFile(Lake.file("base" + i)).commit();
            Table shared = main.loadTable(id);
            // 1. appends: every successful commit must be in the table, no failed one may be
            List<String> ok = Collections.synchronizedList(new ArrayList<>());
            List<String> failed = Collections.synchronizedList(new ArrayList<>());
            int r = i;
            burst(pool, n, errors, t -> {
                Table table = mode.equals("shared") ? shared : own.get(t).loadTable(id);
                String name = "a" + r + "-" + t;
                try {
                    if (t % 2 == 0) table.newFastAppend().appendFile(Lake.file(name)).commit();
                    else table.newAppend().appendFile(Lake.file(name)).commit();
                    ok.add(name);
                } catch (CommitStateUnknownException e) {
                    throw e;
                } catch (RuntimeException e) {
                    failed.add(name);
                    throw e;
                }
            });
            List<String> now = Lake.files(main.loadTable(id));
            for (String s : ok) if (now.stream().filter(f -> f.endsWith("/" + s + ".parquet")).count() != 1) lostAppend++;
            for (String s : failed) if (now.stream().anyMatch(f -> f.endsWith("/" + s + ".parquet"))) phantom++;
            refused += failed.size();
            // 2. compactions of one file: only one may replace it
            AtomicInteger replaced = new AtomicInteger();
            burst(pool, n, errors, t -> {
                Table table = mode.equals("shared") ? shared : own.get(t).loadTable(id);
                table.refresh();
                table.newRewrite().rewriteFiles(Set.of(Lake.file("base" + r)), Set.of(Lake.file("c" + r + "-" + t))).commit();
                replaced.incrementAndGet();
            });
            long compacted = Lake.files(main.loadTable(id)).stream().filter(f -> f.contains("/c" + r + "-")).count();
            if (replaced.get() > 1 || compacted > 1) doubleRewrite++;
            // 3. table properties: every successful commit must keep its key
            List<String> set = Collections.synchronizedList(new ArrayList<>());
            burst(pool, n, errors, t -> {
                Table table = mode.equals("shared") ? shared : own.get(t).loadTable(id);
                table.updateProperties().set("k" + t, "v").commit();
                set.add("k" + t);
            });
            Table after = main.loadTable(id);
            for (String k : set) if (!after.properties().containsKey(k)) lostProp++;
            // 4. creating one table name
            AtomicInteger created = new AtomicInteger();
            burst(pool, n, errors, t -> {
                (mode.equals("shared") ? main : own.get(t)).createTable(TableIdentifier.of("db", "n" + r), Lake.SCHEMA);
                created.incrementAndGet();
            });
            if (created.get() != 1) createdTwice++;
        }
        System.out.println("RESULT " + db + " " + mode + " writers=" + n + " rounds=" + rounds + " appendsAckedButNotExactlyOnce=" + lostAppend
                + " appendsFailedButPresent=" + phantom + " appendsRefused=" + refused + " roundsOneFileCompactedTwice=" + doubleRewrite
                + " propertyCommitsLost=" + lostProp + " roundsTableNotCreatedExactlyOnce=" + createdTwice + " errors=" + errors);
        pool.shutdown();
        if (pg != null) pg.close();
        System.exit(0);
    }

    /** Also used by Maintain. */
    interface Writer { void run(int t) throws Exception; }

    static void burst(ExecutorService pool, int n, Map<String, Integer> errors, Writer w) throws Exception {
        CyclicBarrier gate = new CyclicBarrier(n);
        List<Future<?>> f = new ArrayList<>();
        for (int t = 0; t < n; t++) {
            int tt = t;
            f.add(pool.submit(() -> {
                try {
                    gate.await();
                    w.run(tt);
                } catch (Throwable e) {
                    synchronized (errors) {
                        String key = e.getClass().getSimpleName() + " in " + (w.getClass().getName().contains("Lambda") ? "writer " + tt : "w");
                        if (errors.merge(key, 1, Integer::sum) == 1 && System.getProperty("trace") != null) {
                            System.out.println("FIRST " + key + ": " + e);
                            Arrays.stream(e.getStackTrace()).limit(8).forEach(s -> System.out.println("    at " + s));
                        }
                    }
                }
            }));
        }
        for (var x : f) x.get(120, TimeUnit.SECONDS);
    }
}
