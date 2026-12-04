package com.example;

import static com.example.Cluster.bytes;
import static com.example.Cluster.string;

import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * No async-test-lib: after concurrent conditional writes, do the three nodes hold the same data? Each
 * node's own storage is read directly. Then the leader is stopped and the client reads again.
 */
public final class Replicas {
    public static void main(String[] args) throws Exception {
        try (Cluster c = Cluster.start()) {
            RheaKVStore kv = c.store();
            int keys = 100;
            for (int k = 0; k < keys; k++) kv.bPut("cas" + k, bytes("start"));
            AtomicInteger accepted = new AtomicInteger();
            Map<String, Integer> errors = new ConcurrentSkipListMap<>();
            CyclicBarrier go = new CyclicBarrier(Plain.THREADS);
            Plain.threads(errors, n -> {
                for (int k = 0; k < keys; k++) {
                    Plain.await(go);
                    // every thread tries to move the key from "start" to its own name: exactly one may succeed
                    if (kv.bCompareAndPut("cas" + k, bytes("start"), bytes("t" + n))) accepted.incrementAndGet();
                }
            });
            CyclicBarrier again = new CyclicBarrier(Plain.THREADS);
            Plain.threads(errors, n -> {
                for (int k = 0; k < keys; k++) {
                    Plain.await(again);
                    kv.bPutIfAbsent("pia" + k, bytes("t" + n));
                }
            });
            System.out.println("RESULT compareAndPut from \"start\": keys=" + keys + " accepted=" + accepted + " " + errors);
            for (String prefix : new String[] {"cas", "pia"}) {
                int differ = 0;
                List<String> sample = new ArrayList<>();
                List<String[]> held = new ArrayList<>();
                Thread.sleep(3_000);
                for (int k = 0; k < keys; k++) {
                    String[] v = {c.local(0, prefix + k), c.local(1, prefix + k), c.local(2, prefix + k)};
                    held.add(v);
                    if (!(Objects.equals(v[0], v[1]) && Objects.equals(v[1], v[2]))) {
                        differ++;
                        if (sample.size() < 4) sample.add(prefix + k + "=" + Arrays.toString(v));
                    }
                }
                System.out.println("RESULT " + prefix + " leader=node" + c.leader() + ": keys whose three local copies differ=" + differ + "/" + keys + " " + sample);
            }
            int leader = c.leader();
            String[] before = new String[keys];
            for (int k = 0; k < keys; k++) before[k] = string(kv.bGet("cas" + k));
            c.stop(leader);
            long end = System.currentTimeMillis() + 30_000;
            while (c.leader() < 0 && System.currentTimeMillis() < end) Thread.sleep(100);
            int changed = 0;
            List<String> sample = new ArrayList<>();
            for (int k = 0; k < keys; k++) {
                String now = null;
                for (int attempt = 0; attempt < 50; attempt++) {
                    try {
                        now = string(kv.bGet("cas" + k));
                        break;
                    } catch (RuntimeException e) {
                        Thread.sleep(200);
                    }
                }
                if (!Objects.equals(now, before[k])) {
                    changed++;
                    if (sample.size() < 4) sample.add("cas" + k + ": " + before[k] + " -> " + now);
                }
            }
            System.out.println("RESULT leader node" + leader + " stopped, node" + c.leader() + " leads: linearizable reads that changed with no write="
                    + changed + "/" + keys + " " + sample);
        }
        System.exit(0);
    }
}
