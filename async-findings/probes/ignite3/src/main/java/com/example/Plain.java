package com.example;

import static com.example.Node.key;
import static com.example.Node.value;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.ignite.table.KeyValueView;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.Transaction;
import org.apache.ignite.tx.TransactionOptions;

/** No async-test-lib: Ignite 3 documents every read-write transaction as SERIALIZABLE; 8 threads check it. */
public final class Plain {
    static final int THREADS = 8;
    static Node node;

    public static void main(String[] args) throws Exception {
        try (Node n = Node.start()) {
            node = n;
            for (int run = Integer.getInteger("from", 0); run < Integer.getInteger("to", 1); run++) {
                report(run, "kvCounter", Plain::kvCounter);
                report(run, "sqlCounter", Plain::sqlCounter);
                report(run, "transfers", Plain::transfers);
                report(run, "writeSkew", Plain::writeSkew);
                report(run, "insertOnce", Plain::insertOnce);
                report(run, "countThenInsert", Plain::countThenInsert);
                report(run, "indexedUpdates", Plain::indexedUpdates);
                report(run, "putIfAbsent", Plain::putIfAbsent);
            }
        }
        System.exit(0);
    }

    interface Scenario {
        String run(String table, Map<String, Integer> errors) throws Exception;
    }

    static void report(int run, String name, Scenario s) {
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        long t = System.currentTimeMillis();
        try {
            String table = name + run;
            System.out.println("RESULT run" + run + " " + name + ": " + s.run(table, errors) + " " + errors + " " + (System.currentTimeMillis() - t) + "ms");
        } catch (Throwable e) {
            System.out.println("RESULT run" + run + " " + name + ": FAILED " + brief(e) + " " + errors);
        }
    }

    static void accounts(String table, int rows, long v) {
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, v BIGINT)");
        for (int i = 0; i < rows; i++) node.sql("INSERT INTO " + table + " VALUES (?, ?)", i, v);
    }

    /** Runs the body in a read-write transaction until it commits, counting what made it retry. */
    static boolean commit(Map<String, Integer> errors, java.util.function.Consumer<Transaction> body) {
        for (int attempt = 0; attempt < 200; attempt++) {
            Transaction tx = node.ignite.transactions().begin(new TransactionOptions().timeoutMillis(20_000));
            try {
                body.accept(tx);
                tx.commit();
                return true;
            } catch (RuntimeException e) {
                errors.merge("retried " + e.getClass().getSimpleName(), 1, Integer::sum);
                try {
                    tx.rollback();
                } catch (RuntimeException ignored) {
                    // the transaction is already finished
                }
                pause(1 + ThreadLocalRandom.current().nextInt(Math.min(80, 2 + attempt * 2)));
            }
        }
        return false;
    }

    static String kvCounter(String table, Map<String, Integer> errors) throws Exception {
        accounts(table, 1, 0);
        KeyValueView<Tuple, Tuple> kv = node.kv(table);
        AtomicInteger acked = new AtomicInteger();
        threads(errors, n -> {
            for (int i = 0; i < 15; i++) {
                if (commit(errors, tx -> kv.put(tx, key(0), value(kv.get(tx, key(0)).longValue("v") + 1)))) acked.incrementAndGet();
            }
        });
        return "committed=" + acked + " value=" + kv.get(null, key(0)).longValue("v");
    }

    static String sqlCounter(String table, Map<String, Integer> errors) throws Exception {
        accounts(table, 1, 0);
        AtomicInteger acked = new AtomicInteger();
        threads(errors, n -> {
            for (int i = 0; i < 15; i++) {
                if (commit(errors, tx -> node.ignite.sql().execute(tx, "UPDATE " + table + " SET v = v + 1 WHERE id = 0").close())) acked.incrementAndGet();
            }
        });
        return "committed=" + acked + " value=" + node.number(null, "SELECT v FROM " + table + " WHERE id = 0");
    }

    static String transfers(String table, Map<String, Integer> errors) throws Exception {
        accounts(table, 6, 100);
        KeyValueView<Tuple, Tuple> kv = node.kv(table);
        AtomicInteger bad = new AtomicInteger(), reads = new AtomicInteger();
        threads(errors, n -> {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            for (int i = 0; i < 15; i++) {
                if (n < 6) {
                    int from = r.nextInt(6), to = (from + 1 + r.nextInt(5)) % 6;
                    commit(errors, tx -> {
                        long a = kv.get(tx, key(from)).longValue("v");
                        long b = kv.get(tx, key(to)).longValue("v");
                        kv.put(tx, key(from), value(a - 1));
                        kv.put(tx, key(to), value(b + 1));
                    });
                } else {
                    Transaction ro = node.ignite.transactions().begin(new TransactionOptions().readOnly(true));
                    long sum = node.number(ro, "SELECT SUM(v) FROM " + table);
                    ro.commit();
                    reads.incrementAndGet();
                    if (sum != 600) bad.incrementAndGet();
                }
            }
        });
        return "final sum=" + node.number(null, "SELECT SUM(v) FROM " + table) + " read-only snapshots=" + reads + " with a wrong sum=" + bad;
    }

    /** Two rows must keep a sum >= 0; each transaction reads both and withdraws 100 from one only if the sum allows it. */
    static String writeSkew(String table, Map<String, Integer> errors) throws Exception {
        int pairs = 15;
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, v BIGINT)");
        for (int i = 0; i < pairs * 2; i++) node.sql("INSERT INTO " + table + " VALUES (?, ?)", i, 50);
        KeyValueView<Tuple, Tuple> kv = node.kv(table);
        CyclicBarrier go = new CyclicBarrier(4);
        threads(errors, n -> {
            if (n >= 4) return;
            for (int p = 0; p < pairs; p++) {
                int a = p * 2, b = p * 2 + 1, mine = n % 2 == 0 ? a : b;
                go.await(60, TimeUnit.SECONDS);
                commit(errors, tx -> {
                    long x = kv.get(tx, key(a)).longValue("v"), y = kv.get(tx, key(b)).longValue("v");
                    if (x + y >= 100) kv.put(tx, key(mine), value((mine == a ? x : y) - 100));
                });
            }
        });
        int broken = 0;
        for (int p = 0; p < pairs; p++) {
            if (kv.get(null, key(p * 2)).longValue("v") + kv.get(null, key(p * 2 + 1)).longValue("v") < 0) broken++;
        }
        return "pairs=" + pairs + " with sum below zero=" + broken;
    }

    static String insertOnce(String table, Map<String, Integer> errors) throws Exception {
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, v BIGINT)");
        int keys = 40;
        AtomicIntegerArray winners = new AtomicIntegerArray(keys);
        CyclicBarrier go = new CyclicBarrier(THREADS);
        threads(errors, n -> {
            for (int k = 0; k < keys; k++) {
                go.await(60, TimeUnit.SECONDS);
                try {
                    node.sql("INSERT INTO " + table + " VALUES (?, ?)", k, n);
                    winners.incrementAndGet(k);
                } catch (RuntimeException e) {
                    errors.merge("insert refused " + e.getClass().getSimpleName(), 1, Integer::sum);
                }
            }
        });
        int none = 0, many = 0;
        for (int k = 0; k < keys; k++) {
            if (winners.get(k) == 0) none++;
            if (winners.get(k) > 1) many++;
        }
        return "keys=" + keys + " noWinner=" + none + " severalWinners=" + many + " rows=" + node.number(null, "SELECT COUNT(*) FROM " + table);
    }

    /** At most one row per group: each transaction counts the group's rows and inserts its own only if there are none. */
    static String countThenInsert(String table, Map<String, Integer> errors) throws Exception {
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, g INT)");
        node.sql("CREATE INDEX " + table + "_g ON " + table + " (g)");
        int groups = 30;
        CyclicBarrier go = new CyclicBarrier(THREADS);
        threads(errors, n -> {
            for (int g = 0; g < groups; g++) {
                int group = g;
                go.await(60, TimeUnit.SECONDS);
                commit(errors, tx -> {
                    if (node.number(tx, "SELECT COUNT(*) FROM " + table + " WHERE g = ?", group) == 0) {
                        node.ignite.sql().execute(tx, "INSERT INTO " + table + " VALUES (?, ?)", group * 100 + n, group).close();
                    }
                });
            }
        });
        return "groups=" + groups + " rows=" + node.number(null, "SELECT COUNT(*) FROM " + table);
    }

    /** Rows move between indexed values while others read: afterwards the index must agree with the table. */
    static String indexedUpdates(String table, Map<String, Integer> errors) throws Exception {
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, g INT)");
        node.sql("CREATE INDEX " + table + "_g ON " + table + " USING SORTED (g)");
        for (int i = 0; i < 20; i++) node.sql("INSERT INTO " + table + " VALUES (?, ?)", i, i % 4);
        AtomicInteger wrong = new AtomicInteger(), reads = new AtomicInteger();
        threads(errors, n -> {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            for (int i = 0; i < 15; i++) {
                if (n < 6) {
                    int id = r.nextInt(20), g = r.nextInt(4);
                    commit(errors, tx -> node.ignite.sql().execute(tx, "UPDATE " + table + " SET g = ? WHERE id = ?", g, id).close());
                } else {
                    Transaction ro = node.ignite.transactions().begin(new TransactionOptions().readOnly(true));
                    long total = 0;
                    for (int g = 0; g < 4; g++) total += node.number(ro, "SELECT /*+ FORCE_INDEX(" + table + "_g) */ COUNT(*) FROM " + table + " WHERE g = ?", g);
                    ro.commit();
                    reads.incrementAndGet();
                    if (total != 20) wrong.incrementAndGet();
                }
            }
        });
        long byIndex = 0, byScan = node.number(null, "SELECT /*+ NO_INDEX */ COUNT(*) FROM " + table);
        for (int g = 0; g < 4; g++) byIndex += node.number(null, "SELECT /*+ FORCE_INDEX(" + table + "_g) */ COUNT(*) FROM " + table + " WHERE g = ?", g);
        return "rows by scan=" + byScan + " by index=" + byIndex + " read-only index snapshots=" + reads + " with a wrong total=" + wrong;
    }

    static String putIfAbsent(String table, Map<String, Integer> errors) throws Exception {
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, v BIGINT)");
        KeyValueView<Tuple, Tuple> kv = node.kv(table);
        int keys = 100;
        AtomicIntegerArray winners = new AtomicIntegerArray(keys);
        CyclicBarrier go = new CyclicBarrier(THREADS);
        threads(errors, n -> {
            for (int k = 0; k < keys; k++) {
                go.await(60, TimeUnit.SECONDS);
                try {
                    if (kv.putIfAbsent(null, key(k), value(n))) winners.incrementAndGet(k);
                } catch (RuntimeException e) {
                    errors.merge(brief(e), 1, Integer::sum);
                }
            }
        });
        int none = 0, many = 0;
        for (int k = 0; k < keys; k++) {
            if (winners.get(k) == 0) none++;
            if (winners.get(k) > 1) many++;
        }
        return "keys=" + keys + " noWinner=" + none + " severalWinners=" + many;
    }

    interface Body {
        void run(int n) throws Exception;
    }

    static void threads(Map<String, Integer> errors, Body body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            int n = i;
            fs.add(pool.submit(() -> {
                try {
                    body.run(n);
                } catch (Throwable e) {
                    errors.merge("thread died " + brief(e), 1, Integer::sum);
                }
            }));
        }
        for (Future<?> f : fs) f.get(240, TimeUnit.SECONDS);
        pool.shutdown();
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String brief(Throwable e) {
        String m = e.getClass().getSimpleName() + ": " + e.getMessage();
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}
