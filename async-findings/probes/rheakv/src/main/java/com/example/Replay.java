package com.example;

import static com.example.Cluster.bytes;
import static com.example.Cluster.string;

import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import java.util.*;

/**
 * No concurrency at all: one thread, one call at a time. One follower is down while the writes happen and
 * catches up from the leader's log after a restart. Then each node's own storage is read.
 */
public final class Replay {
    public static void main(String[] args) throws Exception {
        try (Cluster c = Cluster.start()) {
            RheaKVStore kv = c.store();
            int leader = c.leader();
            int down = (leader + 1) % 3;
            c.stop(down);
            int keys = 100;
            int[] refused = new int[3];
            for (int k = 0; k < keys; k++) {
                kv.bPut("cas" + k, bytes("start"));
                if (!kv.bCompareAndPut("cas" + k, bytes("start"), bytes("first"))) throw new IllegalStateException("first compareAndPut");
                if (!kv.bCompareAndPut("cas" + k, bytes("start"), bytes("second"))) refused[0]++;
            }
            for (int k = 0; k < keys; k++) {
                if (kv.bPutIfAbsent("pia" + k, bytes("first")) != null) throw new IllegalStateException("first putIfAbsent");
            }
            for (int k = 0; k < keys; k++) {
                if (kv.bPutIfAbsent("pia" + k, bytes("second")) != null) refused[1]++;
            }
            // two sequences of writes of one operation each, so the log holds long runs of the same operation
            for (int k = 0; k < keys; k++) kv.bPut("run" + k, bytes("start"));
            for (int k = 0; k < keys; k++) kv.bCompareAndPut("run" + k, bytes("start"), bytes("first"));
            for (int k = 0; k < keys; k++) {
                if (!kv.bCompareAndPut("run" + k, bytes("start"), bytes("second"))) refused[2]++;
            }
            System.out.println("RESULT one thread, node" + down + " down: second compareAndPut(start) refused " + refused[0] + "/100 (interleaved), "
                    + refused[2] + "/100 (in runs); second putIfAbsent refused " + refused[1] + "/100");
            c.restart(down);
            Thread.sleep(8_000);
            for (String prefix : new String[] {"cas", "pia", "run"}) {
                int differ = 0;
                List<String> sample = new ArrayList<>();
                for (int k = 0; k < keys; k++) {
                    String l = c.local(leader, prefix + k), f = c.local(down, prefix + k);
                    if (!Objects.equals(l, f)) {
                        differ++;
                        if (sample.size() < 2) sample.add(prefix + k + ": leader=" + l + " restarted=" + f);
                    }
                }
                System.out.println("RESULT " + prefix + " after catch-up: restarted node differs from leader on " + differ + "/100 " + sample);
            }
        }
        System.exit(0);
    }
}
