package com.example;

import static com.example.Node.key;
import static com.example.Node.value;

import java.util.*;
import java.util.concurrent.*;
import org.apache.ignite.table.KeyValueView;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.Transaction;
import org.apache.ignite.tx.TransactionOptions;

/** No async-test-lib: which committed increments go missing, and what a commit says after the transaction timed out. */
public final class Lost {
    public static void main(String[] args) throws Exception {
        try (Node node = Node.start()) {
            Plain.node = node;
            for (long sleep : new long[] {0, 3_000, 8_000}) {
                String t = "late" + sleep;
                Plain.accounts(t, 1, 0);
                KeyValueView<Tuple, Tuple> kv = node.kv(t);
                Transaction tx = node.ignite.transactions().begin(new TransactionOptions().timeoutMillis(1_000));
                String did = "";
                try {
                    kv.put(tx, key(0), value(kv.get(tx, key(0)).longValue("v") + 1));
                    did += "put ok; ";
                    Thread.sleep(sleep);
                    tx.commit();
                    did += "commit returned normally";
                } catch (RuntimeException e) {
                    did += Plain.brief(e);
                }
                System.out.println("RESULT timeout 1000 ms, commit after " + sleep + " ms: " + did + "; value=" + kv.get(null, key(0)).longValue("v"));
            }
            for (int round = 0; round < 3; round++) {
                String t = "counter" + round;
                Plain.accounts(t, 1, 0);
                KeyValueView<Tuple, Tuple> kv = node.kv(t);
                long timeout = Long.getLong("timeout", 20_000);
                Queue<String> committed = new ConcurrentLinkedQueue<>();
                Map<Long, List<String>> byRead = new ConcurrentSkipListMap<>();
                Map<String, Integer> errors = new ConcurrentSkipListMap<>();
                long begin = System.currentTimeMillis();
                Plain.threads(errors, n -> {
                    for (int i = 0; i < 10; i++) {
                        for (int attempt = 0; attempt < 200 && System.currentTimeMillis() - begin < 100_000; attempt++) {
                            Transaction tx = node.ignite.transactions().begin(new TransactionOptions().timeoutMillis(timeout));
                            long t0 = System.currentTimeMillis();
                            try {
                                long read = kv.get(tx, key(0)).longValue("v");
                                long t1 = System.currentTimeMillis();
                                kv.put(tx, key(0), value(read + 1));
                                long t2 = System.currentTimeMillis();
                                tx.commit();
                                long t3 = System.currentTimeMillis();
                                String how = "thread " + n + " attempt " + attempt + " get " + (t1 - t0) + "ms put " + (t2 - t1) + "ms commit " + (t3 - t2) + "ms ended at " + (t3 - begin);
                                committed.add(how);
                                byRead.computeIfAbsent(read, k -> new CopyOnWriteArrayList<>()).add(how);
                                break;
                            } catch (RuntimeException e) {
                                errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                                try {
                                    tx.rollback();
                                } catch (RuntimeException ignored) {
                                    // already finished
                                }
                                Plain.pause(1 + ThreadLocalRandom.current().nextInt(Math.min(80, 2 + attempt * 2)));
                            }
                        }
                    }
                });
                long end = kv.get(null, key(0)).longValue("v");
                System.out.println("RESULT counter" + round + " timeout " + timeout + " ms: committed=" + committed.size() + " value=" + end + " " + errors);
                byRead.forEach((read, who) -> {
                    if (who.size() > 1) System.out.println("RESULT   read " + read + " by " + who.size() + " committed transactions: " + who);
                });
                for (long v = 0; v < end; v++) if (!byRead.containsKey(v)) System.out.println("RESULT   value " + v + " read by no committed transaction");
            }
        }
        System.exit(0);
    }
}
