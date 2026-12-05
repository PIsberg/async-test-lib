package com.example;

import static com.example.Plain.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.*;

/** No async-test-lib: a compacted topic may drop old values of a key, never the newest acknowledged one. */
public final class Compact {
    public static void main(String[] args) throws Exception {
        if (System.getProperty("compactEvery") == null) System.setProperty("compactEvery", "3000");
        try (Mq m = Mq.start()) {
            Plain.mq = m;
            for (int run = 0; run < Integer.getInteger("runs", 2); run++) {
                if (!Boolean.getBoolean("restartsOnly")) report("writes" + run, n -> compact(n, false));
                if (!Boolean.getBoolean("writesOnly")) report("restarts" + run, n -> compact(n, true));
            }
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    /** 8 writers, 400 keys each written by one writer with rising versions, 40 s of writes while compaction runs. */
    static String compact(String name, boolean restarts) throws Exception {
        int keys = 3200, queues = 2;
        mq.topic(name, queues, Map.of("+cleanup.policy", "COMPACTION"));
        pause(500);
        DefaultMQProducer p = mq.producer("p-" + name);
        Map<String, Long> acked = new ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        AtomicLong sends = new AtomicLong();
        System.out.println("RESULT route after create: " + mq.route(name));
        for (int n = 0; n < 8; n++) {
            int t = n;
            fs.add(pool.submit(() -> write(p, name, t, acked, sends, stop)));
        }
        if (restarts) {
            for (int i = 0; i < 4; i++) {
                pause(10_000);
                Restart.restart();
            }
        } else {
            pause(1_000L * Integer.getInteger("seconds", 40));
        }
        stop.set(true);
        for (Future<?> f : fs) f.get();
        pause(12_000);
        System.out.println("RESULT route after writes: " + mq.route(name) + " acked=" + sends);
        String result = "keys=" + keys + " acknowledged sends=" + sends + " " + read(mq.namesrv, name, acked, "r1");
        System.out.println("RESULT before last restart: " + result);
        mq.errors();
        Restart.restart();
        pause(5_000);
        result += " | after one more restart " + read(mq.namesrv, name, acked, "r2");
        p.shutdown();
        pool.shutdown();
        return result;
    }

    /** One writer: 400 keys of its own with rising versions, the first 200 written once early and never again. */
    static void write(DefaultMQProducer p, String topic, int t, Map<String, Long> acked, AtomicLong sends, AtomicBoolean stop) {
        Random r = new Random(t);
        byte[] pad = new byte[200];
        for (long version = 1; !stop.get(); version++) {
            // half the keys are written once early and never again: only compaction can lose them
            int k = t + 8 * (version <= 200 ? (int) version - 1 : 200 + r.nextInt(200));
            String key = "k" + k;
            Message m = new Message(topic, (version + ":" + new String(pad, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
            m.setKeys(key);
            try {
                if (p.send(m, (list, msg, arg) -> list.get(Math.floorMod(arg.hashCode(), list.size())), key).getSendStatus() == SendStatus.SEND_OK) {
                    acked.put(key, version);
                    sends.incrementAndGet();
                }
            } catch (Exception e) {
                // unacknowledged: the key's expected value stays at the last acknowledged one
            }
            pause(1);
        }
    }

    static String read(String namesrv, String topic, Map<String, Long> acked, String tag) throws Exception {
        DefaultLitePullConsumer c = new DefaultLitePullConsumer("g-" + topic + tag);
        c.setNamesrvAddr(namesrv);
        c.setInstanceName(topic + tag);
        c.setAutoCommit(false);
        c.setPullBatchSize(32);
        c.start();
        Collection<MessageQueue> mqs = c.fetchMessageQueues(topic);
        c.assign(mqs);
        for (MessageQueue q : mqs) c.seekToBegin(q);
        Map<String, Long> seen = new HashMap<>();
        long records = 0, quietSince = System.currentTimeMillis(), end = quietSince + 90_000;
        while (System.currentTimeMillis() < end && System.currentTimeMillis() - quietSince < 8_000) {
            for (MessageExt m : c.poll(500)) {
                records++;
                quietSince = System.currentTimeMillis();
                String body = new String(m.getBody(), StandardCharsets.UTF_8);
                seen.merge(m.getKeys(), Long.parseLong(body.substring(0, body.indexOf(':'))), Math::max);
            }
        }
        c.shutdown();
        long missing = acked.keySet().stream().filter(k -> !seen.containsKey(k)).count();
        long stale = acked.entrySet().stream().filter(e -> seen.containsKey(e.getKey()) && seen.get(e.getKey()) < e.getValue()).count();
        return "read " + records + " records: keys acknowledged=" + acked.size() + " missing=" + missing + " older than acknowledged=" + stale;
    }
}
