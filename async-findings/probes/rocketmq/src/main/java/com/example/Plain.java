package com.example;

import static com.example.Mq.message;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.*;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.*;

/** No async-test-lib: delivery promises of a one-broker RocketMQ under concurrent producers and changing consumers. */
public final class Plain {
    static Mq mq;

    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> e.printStackTrace());
        try (Mq m = Mq.start()) {
            mq = m;
            for (int run = 0; run < Integer.getInteger("runs", 1); run++) {
                report("churn" + run, Plain::churn);
                report("orderly" + run, Plain::orderly);
                report("retry" + run, Plain::retry);
                report("delay" + run, Plain::delay);
                report("transaction" + run, Plain::transaction);
            }
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    interface Scenario {
        String run(String name) throws Exception;
    }

    static void report(String name, Scenario s) {
        long t = System.currentTimeMillis();
        try {
            System.out.println("RESULT " + name + ": " + s.run(name) + " " + (System.currentTimeMillis() - t) + "ms");
        } catch (Throwable e) {
            System.out.println("RESULT " + name + ": FAILED " + brief(e));
            e.printStackTrace();
        }
    }

    static DefaultMQPushConsumer consumer(String group, String topic, String instance, MessageListener listener) throws Exception {
        DefaultMQPushConsumer c = new DefaultMQPushConsumer(group);
        c.setNamesrvAddr(mq.namesrv);
        c.setInstanceName(instance);
        c.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        c.subscribe(topic, "*");
        if (listener instanceof MessageListenerOrderly o) c.registerMessageListener(o);
        else c.registerMessageListener((MessageListenerConcurrently) listener);
        c.start();
        return c;
    }

    static String body(MessageExt m) {
        return new String(m.getBody(), StandardCharsets.UTF_8);
    }

    /** Four producers send while consumers of one group join and leave; every SEND_OK message must reach a listener. */
    static String churn(String name) throws Exception {
        mq.topic(name, 8, Map.of());
        Set<String> sent = ConcurrentHashMap.newKeySet();
        Map<String, AtomicInteger> got = new ConcurrentHashMap<>();
        MessageListenerConcurrently listener = (list, ctx) -> {
            for (MessageExt m : list) got.computeIfAbsent(body(m), k -> new AtomicInteger()).incrementAndGet();
            pause(2);
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        };
        DefaultMQPushConsumer first = consumer("g-" + name, name, "c0", listener);
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        DefaultMQProducer p = mq.producer("p-" + name);
        List<Future<?>> fs = new ArrayList<>();
        for (int n = 0; n < 4; n++) {
            int t = n;
            fs.add(pool.submit(() -> {
                for (int i = 0; !stop.get(); i++) {
                    try {
                        if (p.send(message(name, t + ":" + i)).getSendStatus() == SendStatus.SEND_OK) sent.add(t + ":" + i);
                    } catch (Exception e) {
                        System.out.println("send " + brief(e));
                    }
                    pause(3);
                }
            }));
        }
        for (int round = 1; round <= 8; round++) {
            DefaultMQPushConsumer extra = consumer("g-" + name, name, "c" + round, listener);
            pause(2_500);
            extra.shutdown();
            pause(1_000);
        }
        stop.set(true);
        for (Future<?> f : fs) f.get();
        long end = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < end && !got.keySet().containsAll(sent)) pause(500);
        long missing = sent.stream().filter(s -> !got.containsKey(s)).count();
        long twice = got.values().stream().filter(v -> v.get() > 1).count();
        first.shutdown();
        p.shutdown();
        pool.shutdown();
        return "sent=" + sent.size() + " never delivered=" + missing + " delivered more than once=" + twice;
    }

    /** One producer per key sends in order; orderly consumers join and leave. */
    static String orderly(String name) throws Exception {
        mq.topic(name, 4, Map.of());
        Map<String, Integer> last = new ConcurrentHashMap<>();
        Map<Integer, AtomicInteger> inQueue = new ConcurrentHashMap<>();
        AtomicInteger skipped = new AtomicInteger(), overlap = new AtomicInteger(), delivered = new AtomicInteger();
        MessageListenerOrderly listener = (list, ctx) -> {
            int q = ctx.getMessageQueue().getQueueId();
            if (inQueue.computeIfAbsent(q, k -> new AtomicInteger()).incrementAndGet() > 1) overlap.incrementAndGet();
            for (MessageExt m : list) {
                String[] parts = body(m).split(":");
                int seq = Integer.parseInt(parts[1]);
                Integer before = last.get(parts[0]);
                // a redelivery may go back; a jump forward over an undelivered message may not happen
                if (seq > (before == null ? 0 : before + 1)) skipped.incrementAndGet();
                last.merge(parts[0], seq, Math::max);
                delivered.incrementAndGet();
            }
            pause(2);
            inQueue.get(q).decrementAndGet();
            return ConsumeOrderlyStatus.SUCCESS;
        };
        DefaultMQPushConsumer first = consumer("g-" + name, name, "c0", listener);
        pause(3_000);
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        DefaultMQProducer p = mq.producer("p-" + name);
        Map<String, Integer> sentUpTo = new ConcurrentHashMap<>();
        List<Future<?>> fs = new ArrayList<>();
        for (int n = 0; n < 4; n++) {
            int t = n;
            fs.add(pool.submit(() -> {
                for (int i = 0; !stop.get(); ) {
                    try {
                        SendResult r = p.send(message(name, t + ":" + i), (queues, msg, arg) -> queues.get(t % queues.size()), null);
                        if (r.getSendStatus() == SendStatus.SEND_OK) sentUpTo.put(Integer.toString(t), i++);
                    } catch (Exception e) {
                        System.out.println("send " + brief(e));
                    }
                    pause(5);
                }
            }));
        }
        for (int round = 1; round <= 6; round++) {
            DefaultMQPushConsumer extra = consumer("g-" + name, name, "c" + round, listener);
            pause(4_000);
            extra.shutdown();
            pause(2_000);
        }
        stop.set(true);
        for (Future<?> f : fs) f.get();
        long end = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < end && !sentUpTo.entrySet().stream().allMatch(e -> e.getValue().equals(last.get(e.getKey())))) pause(500);
        first.shutdown();
        p.shutdown();
        pool.shutdown();
        long behind = sentUpTo.entrySet().stream().mapToLong(e -> e.getValue() - last.getOrDefault(e.getKey(), -1)).sum();
        return "sent=" + sentUpTo.values().stream().mapToInt(v -> v + 1).sum() + " delivered=" + delivered + " skipped ahead=" + skipped
                + " concurrent in one queue=" + overlap + " (across consumers) still undelivered at end=" + behind;
    }

    /** The listener fails every message's first two deliveries; each must come back until it succeeds. */
    static String retry(String name) throws Exception {
        mq.topic(name, 4, Map.of());
        Map<String, AtomicInteger> tries = new ConcurrentHashMap<>();
        Set<String> done = ConcurrentHashMap.newKeySet();
        MessageListenerConcurrently listener = (list, ctx) -> {
            MessageExt m = list.get(0);
            if (tries.computeIfAbsent(body(m), k -> new AtomicInteger()).incrementAndGet() < 3) {
                ctx.setDelayLevelWhenNextConsume(1);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
            done.add(body(m));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        };
        DefaultMQPushConsumer c = consumer("g-" + name, name, "c0", listener);
        DefaultMQProducer p = mq.producer("p-" + name);
        for (int i = 0; i < 300; i++) p.send(message(name, "r" + i));
        long end = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < end && done.size() < 300) pause(500);
        c.shutdown();
        p.shutdown();
        return "sent=300 succeeded=" + done.size();
    }

    /** Arbitrary-delay messages from 8 threads: all arrive, none early. */
    static String delay(String name) throws Exception {
        mq.topic(name, 4, Map.of("+message.type", "DELAY"));
        Map<String, Long> due = new ConcurrentHashMap<>();
        Map<String, Long> arrived = new ConcurrentHashMap<>();
        AtomicInteger early = new AtomicInteger();
        MessageListenerConcurrently listener = (list, ctx) -> {
            for (MessageExt m : list) {
                long now = System.currentTimeMillis();
                Long d = due.get(body(m));
                if (d != null && now < d - 1_000) early.incrementAndGet();
                arrived.putIfAbsent(body(m), now);
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        };
        DefaultMQPushConsumer c = consumer("g-" + name, name, "c0", listener);
        DefaultMQProducer p = mq.producer("p-" + name);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int n = 0; n < 8; n++) {
            int t = n;
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 150; i++) {
                    String id = t + ":" + i;
                    Message m = message(name, id);
                    long at = System.currentTimeMillis() + 1_000 + ThreadLocalRandom.current().nextInt(15_000);
                    m.setDeliverTimeMs(at);
                    due.put(id, at);
                    try {
                        if (p.send(m).getSendStatus() != SendStatus.SEND_OK) due.remove(id);
                    } catch (Exception e) {
                        due.remove(id);
                        System.out.println("send " + brief(e));
                    }
                }
            }));
        }
        for (Future<?> f : fs) f.get();
        long end = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < end && !arrived.keySet().containsAll(due.keySet())) pause(500);
        long missing = due.keySet().stream().filter(k -> !arrived.containsKey(k)).count();
        long late = due.entrySet().stream().filter(e -> arrived.containsKey(e.getKey()) && arrived.get(e.getKey()) - e.getValue() > 5_000).count();
        c.shutdown();
        p.shutdown();
        pool.shutdown();
        return "accepted=" + due.size() + " never delivered=" + missing + " early by over 1 s=" + early + " late by over 5 s=" + late;
    }

    /** Transactional sends from 8 threads: committed ones arrive, rolled back ones never; unknown ones are decided by the check. */
    static String transaction(String name) throws Exception {
        mq.topic(name, 4, Map.of("+message.type", "TRANSACTION"));
        Set<String> got = ConcurrentHashMap.newKeySet();
        DefaultMQPushConsumer c = consumer("g-" + name, name, "c0", (MessageListenerConcurrently) (list, ctx) -> {
            list.forEach(m -> got.add(body(m)));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        TransactionMQProducer p = new TransactionMQProducer("tp-" + name);
        p.setNamesrvAddr(mq.namesrv);
        p.setSendMsgTimeout(10_000);
        p.setTransactionListener(new TransactionListener() {
            @Override
            public LocalTransactionState executeLocalTransaction(Message m, Object arg) {
                int i = (Integer) arg;
                return i % 4 == 0 ? LocalTransactionState.COMMIT_MESSAGE : i % 4 == 1 ? LocalTransactionState.ROLLBACK_MESSAGE : LocalTransactionState.UNKNOW;
            }

            @Override
            public LocalTransactionState checkLocalTransaction(MessageExt m) {
                int i = Integer.parseInt(body(m).split(":")[1]);
                return i % 4 == 2 ? LocalTransactionState.COMMIT_MESSAGE : LocalTransactionState.ROLLBACK_MESSAGE;
            }
        });
        p.start();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int n = 0; n < 8; n++) {
            int t = n;
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 100; i++) {
                    try {
                        p.sendMessageInTransaction(message(name, t + ":" + i), i);
                    } catch (Exception e) {
                        System.out.println("send " + brief(e));
                    }
                }
            }));
        }
        for (Future<?> f : fs) f.get();
        long end = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < end && got.size() < 400) pause(500);
        pause(10_000);
        long committed = got.stream().filter(s -> Integer.parseInt(s.split(":")[1]) % 2 == 0).count();
        long wrong = got.size() - committed;
        c.shutdown();
        p.shutdown();
        pool.shutdown();
        return "committed (at once or by check)=400 delivered of those=" + committed + " rolled back but delivered=" + wrong;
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
        m = m.replace('\n', ' ');
        return m.length() > 200 ? m.substring(0, 200) : m;
    }
}
