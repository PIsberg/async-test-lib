package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ratis.client.RaftClient;

/**
 * Eight clients increment a replicated counter while the leader is repeatedly stopped and restarted.
 * Checks that every acknowledged value is distinct, that no acknowledged increment is lost or applied
 * twice, that a client's read after its own write is not older, and that the three replicas end equal.
 *
 * Arguments: seconds to run, "kill" or "steady" (control), "linearizable" or "default" (read option).
 */
public class Failover {
    public static void main(String[] args) throws Exception {
        long seconds = Long.parseLong(args[0]);
        boolean kill = args[1].equals("kill"), linearizable = args[2].equals("linearizable");
        try (Cluster cluster = new Cluster(linearizable)) {
            AtomicBoolean stop = new AtomicBoolean();
            Map<Long, Integer> acknowledged = new ConcurrentHashMap<>();
            AtomicInteger duplicates = new AtomicInteger(), failedWrites = new AtomicInteger(), staleReads = new AtomicInteger(),
                    reads = new AtomicInteger(), failedReads = new AtomicInteger(), kills = new AtomicInteger();
            AtomicLong highest = new AtomicLong();
            Thread[] clients = new Thread[8];
            for (int c = 0; c < clients.length; c++) {
                int me = c;
                clients[c] = new Thread(() -> {
                    try (RaftClient client = cluster.client()) {
                        while (!stop.get()) {
                            long written;
                            try {
                                written = Cluster.increment(client);
                            } catch (Exception e) {
                                failedWrites.incrementAndGet();
                                continue;
                            }
                            if (acknowledged.put(written, me) != null) duplicates.incrementAndGet();
                            highest.accumulateAndGet(written, Math::max);
                            try {
                                long floor = highest.get();
                                long seen = Cluster.read(client);
                                reads.incrementAndGet();
                                if (seen < floor) staleReads.incrementAndGet();
                            } catch (Exception e) {
                                failedReads.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                });
                clients[c].start();
            }
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            while (System.nanoTime() < end) {
                Thread.sleep(1500);
                int leader = cluster.leader();
                if (kill && leader >= 0) {
                    cluster.servers[leader].close();
                    cluster.servers[leader] = null;
                    kills.incrementAndGet();
                    Thread.sleep(1500);
                    cluster.start(leader, false);
                }
            }
            stop.set(true);
            for (Thread t : clients) t.join();
            Thread.sleep(5000);
            StringBuilder settling = new StringBuilder();
            for (int wait = 5; wait <= 65; wait += 20) {
                settling.append(" at").append(wait).append("s=");
                for (int i = 0; i < 3; i++) settling.append(cluster.describe(i)).append(i < 2 ? "," : "");
                if (cluster.counters[0].value() == cluster.counters[1].value() && cluster.counters[1].value() == cluster.counters[2].value()) break;
                if (wait < 65) Thread.sleep(20000);
            }
            long[] values = {cluster.counters[0].value(), cluster.counters[1].value(), cluster.counters[2].value()};
            long finalRead;
            try (RaftClient client = cluster.client()) {
                finalRead = Cluster.read(client);
            }
            long applied = finalRead - acknowledged.size();
            System.out.println("RESULT " + String.join(" ", args) + " leaderStops=" + kills + " acknowledged=" + acknowledged.size() + " highestAcknowledged=" + highest
                    + " finalRead=" + finalRead + " appliedBeyondAcknowledged=" + applied + " failedWrites=" + failedWrites + " duplicateReplies=" + duplicates
                    + " reads=" + reads + " readsOlderThanAcknowledged=" + staleReads + " failedReads=" + failedReads
                    + " replicas=" + values[0] + "," + values[1] + "," + values[2] + settling);
        }
        System.exit(0);
    }
}
