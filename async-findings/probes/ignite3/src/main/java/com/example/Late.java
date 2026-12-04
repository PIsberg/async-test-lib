package com.example;

import static com.example.Node.key;
import static com.example.Node.value;

import java.util.concurrent.*;
import org.apache.ignite.Ignite;
import org.apache.ignite.client.IgniteClient;
import org.apache.ignite.table.KeyValueView;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.Transaction;
import org.apache.ignite.tx.TransactionOptions;

/**
 * No async-test-lib, one write at a time: what the caller is told when a read-write transaction outlives its
 * timeout. Every case writes 1 over 0 (the transfer moves 1) and then reads what is stored.
 */
public final class Late {
    static Node node;

    public static void main(String[] args) throws Exception {
        try (Node n = Node.start(); IgniteClient client = IgniteClient.builder().addresses("127.0.0.1:" + Node.clientPort).build()) {
            node = n;
            for (Ignite api : new Ignite[] {n.ignite, client}) {
                String who = api == client ? "client" : "embedded";
                row(who, "commit", t -> {
                    KeyValueView<Tuple, Tuple> kv = api.tables().table(t).keyValueView();
                    Transaction tx = api.transactions().begin(shortTimeout());
                    kv.put(tx, key(0), value(1));
                    sleep(3_000);
                    tx.commit();
                });
                row(who, "commitAsync", t -> {
                    KeyValueView<Tuple, Tuple> kv = api.tables().table(t).keyValueView();
                    Transaction tx = api.transactions().begin(shortTimeout());
                    kv.put(tx, key(0), value(1));
                    sleep(3_000);
                    tx.commitAsync().join();
                });
                row(who, "runInTransaction", t -> {
                    KeyValueView<Tuple, Tuple> kv = api.tables().table(t).keyValueView();
                    api.transactions().runInTransaction(tx -> {
                        kv.put(tx, key(0), value(1));
                        sleep(3_000);
                    }, shortTimeout());
                });
                row(who, "runInTransactionAsync", t -> {
                    KeyValueView<Tuple, Tuple> kv = api.tables().table(t).keyValueView();
                    api.transactions().runInTransactionAsync(tx -> kv.putAsync(tx, key(0), value(1))
                            .thenCompose(x -> CompletableFuture.runAsync(() -> sleep(3_000))), shortTimeout()).join();
                });
                row(who, "SQL update then commit", t -> {
                    Transaction tx = api.transactions().begin(shortTimeout());
                    api.sql().execute(tx, "UPDATE " + t + " SET v = 1 WHERE id = 0").close();
                    sleep(3_000);
                    tx.commit();
                });
                row(who, "put that waits for a lock past the timeout, then commit", t -> {
                    KeyValueView<Tuple, Tuple> kv = api.tables().table(t).keyValueView();
                    Transaction older = api.transactions().begin(shortTimeout());
                    kv.get(older, key(1));
                    sleep(20);
                    Transaction holder = n.ignite.transactions().begin(new TransactionOptions().timeoutMillis(60_000));
                    n.kv(t).put(holder, key(0), value(7));
                    CompletableFuture<Void> release = CompletableFuture.runAsync(() -> {
                        sleep(3_000);
                        holder.rollback();
                    });
                    kv.put(older, key(0), value(1));
                    System.out.println("RESULT   (" + who + ") the waiting put returned normally");
                    release.join();
                    older.commit();
                });
                row(who, "control: no timeout reached", t -> {
                    KeyValueView<Tuple, Tuple> kv = api.tables().table(t).keyValueView();
                    api.transactions().runInTransaction(tx -> {
                        kv.put(tx, key(0), value(1));
                    }, shortTimeout());
                });
            }
            row("embedded", "runInTransaction with no options, closure takes 35 s", t -> {
                KeyValueView<Tuple, Tuple> kv = n.kv(t);
                n.ignite.transactions().runInTransaction(tx -> {
                    kv.put(tx, key(0), value(1));
                    sleep(35_000);
                });
            });
        }
        System.exit(0);
    }

    interface Case {
        void run(String table) throws Exception;
    }

    static int tables;

    static void row(String who, String name, Case c) {
        String t = "late" + tables++;
        String said;
        try {
            Plain.node = node;
            Plain.accounts(t, 2, 0);
            c.run(t);
            said = "reported success";
        } catch (Throwable e) {
            said = "failed: " + Plain.brief(e);
        }
        System.out.println("RESULT " + who + " | " + name + " | " + said + " | stored value=" + node.kv(t).get(null, key(0)).longValue("v"));
    }

    static TransactionOptions shortTimeout() {
        return new TransactionOptions().timeoutMillis(1_000);
    }

    static void sleep(long millis) {
        Plain.pause(millis);
    }
}
