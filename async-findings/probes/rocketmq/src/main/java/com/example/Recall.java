package com.example;

import static com.example.Mq.message;
import static com.example.Plain.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.*;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.message.*;

/** No async-test-lib: a recall the broker answers with success must keep the delayed message from being delivered. */
public final class Recall {
    public static void main(String[] args) throws Exception {
        try (Mq m = Mq.start()) {
            Plain.mq = m;
            for (long lead : new long[] {3_000, 1_000, 200, 50, 10}) report("idle" + lead, n -> recall(n, lead, 0, false));
            for (int busy : new int[] {16, 64}) report("busy" + busy, n -> recall(n, 1_000, busy, false));
            report("restart", n -> recall(n, 8_000, 0, true));
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    /** 300 delayed messages, each recalled "lead" ms before the second the broker's timer wheel files it under. */
    static String recall(String name, long lead, int busy, boolean restart) throws Exception {
        mq.topic(name, 4, Map.of("+message.type", "DELAY"));
        String other = name + "-other";
        mq.topic(other, 4, Map.of("+message.type", "DELAY"));
        Set<String> delivered = ConcurrentHashMap.newKeySet();
        DefaultMQPushConsumer c = Restart.start("g-" + name, name, "c0", false, (list, ctx) -> {
            list.forEach(m -> delivered.add(body(m)));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        DefaultMQProducer p = mq.producer("p-" + name);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger background = new AtomicInteger();
        ExecutorService noise = Executors.newFixedThreadPool(Math.max(1, busy));
        long base = (System.currentTimeMillis() / 1000 + lead / 1000 + 6) * 1000;
        Map<String, String> handles = new ConcurrentHashMap<>();
        Map<String, Long> slots = new ConcurrentHashMap<>();
        for (int i = 0; i < 300; i++) {
            Message m = message(name, "d" + i);
            long slot = base + (i % 10) * 1000;
            m.setDeliverTimeMs(slot + 500);
            SendResult r = p.send(m);
            handles.put("d" + i, r.getRecallHandle());
            slots.put("d" + i, slot);
        }
        for (int n = 0; n < busy; n++) {
            noise.submit(() -> {
                byte[] body = new byte[4096];
                while (!stop.get()) {
                    Message m = new Message(other, body);
                    m.setDelayTimeSec(3_600);
                    try {
                        p.send(m);
                        background.incrementAndGet();
                    } catch (Exception e) {
                        // flow control under load is expected
                    }
                }
            });
        }
        Set<String> recalled = ConcurrentHashMap.newKeySet();
        AtomicInteger refused = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        ScheduledExecutorService at = Executors.newScheduledThreadPool(32);
        List<Future<?>> fs = new ArrayList<>();
        for (String id : handles.keySet()) {
            long wait = slots.get(id) - lead - System.currentTimeMillis();
            fs.add(at.schedule(() -> {
                try {
                    p.recallMessage(name, handles.get(id));
                    recalled.add(id);
                } catch (Exception e) {
                    refused.incrementAndGet();
                    reasons.computeIfAbsent(brief(e).replaceAll("[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                }
            }, Math.max(0, wait), TimeUnit.MILLISECONDS));
        }
        for (Future<?> f : fs) f.get();
        if (restart) {
            Restart.restart();
        }
        pause(Math.max(0, base + 10_000 - System.currentTimeMillis()) + 20_000);
        stop.set(true);
        noise.shutdown();
        noise.awaitTermination(30, TimeUnit.SECONDS);
        long both = recalled.stream().filter(delivered::contains).count();
        long neither = handles.keySet().stream().filter(id -> !recalled.contains(id) && !delivered.contains(id)).count();
        at.shutdown();
        c.shutdown();
        p.shutdown();
        return "lead=" + lead + "ms background senders=" + busy + " (" + background + " sends) recall accepted=" + recalled.size() + " accepted AND delivered=" + both
                + " refused=" + refused + " refused and not delivered=" + neither + " " + (reasons.size() > 2 ? reasons.size() + " reasons" : reasons);
    }
}
