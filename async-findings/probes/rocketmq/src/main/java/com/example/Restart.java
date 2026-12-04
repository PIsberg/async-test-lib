package com.example;

import static com.example.Mq.message;
import static com.example.Plain.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.*;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.*;
import org.apache.rocketmq.remoting.protocol.body.SetMessageRequestModeRequestBody;

/** No async-test-lib: pop consumption, and clean broker restarts while messages are in flight. */
public final class Restart {
    public static void main(String[] args) throws Exception {
        try (Mq m = Mq.start()) {
            Plain.mq = m;
            for (String name : System.getProperty("only", "popChurn,popRestart,pushRestart,delayRestart,levelRestart,transactionRestart").split(",")) {
                switch (name) {
                    case "popChurn" -> report(name, n -> consumeUnder(n, true, false));
                    case "popRestart" -> report(name, n -> consumeUnder(n, true, true));
                    case "pushRestart" -> report(name, n -> consumeUnder(n, false, true));
                    case "delayRestart" -> report(name, n -> delayed(n, false));
                    case "levelRestart" -> report(name, n -> delayed(n, true));
                    case "transactionRestart" -> report(name, Restart::transaction);
                    default -> throw new IllegalArgumentException(name);
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    static void restart() throws Exception {
        mq.stopBroker();
        if (Boolean.getBoolean("scratch")) System.out.println("RESULT left in scratch folders after a clean shutdown: " + mq.scratch());
        pause(2_000);
        mq.startBroker();
    }

    static void pop(String topic, String group) {
        SetMessageRequestModeRequestBody body = new SetMessageRequestModeRequestBody();
        body.setTopic(topic);
        body.setConsumerGroup(group);
        body.setMode(MessageRequestMode.POP);
        body.setPopShareQueueNum(0);
        mq.broker.getQueryAssignmentProcessor().getMessageRequestModeManager().setMessageRequestMode(topic, group, body);
        mq.broker.getQueryAssignmentProcessor().getMessageRequestModeManager().persist();
    }

    static DefaultMQPushConsumer start(String group, String topic, String instance, boolean pop, MessageListenerConcurrently l) throws Exception {
        DefaultMQPushConsumer c = new DefaultMQPushConsumer(group);
        c.setNamesrvAddr(mq.namesrv);
        c.setInstanceName(instance);
        c.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        c.setClientRebalance(!pop);
        if (pop) c.setPopInvisibleTime(10_000);
        c.subscribe(topic, "*");
        c.registerMessageListener(l);
        c.start();
        return c;
    }

    /** Producers send while consumers join and leave, or while the broker is restarted; a tenth of the messages fail once. */
    static String consumeUnder(String name, boolean pop, boolean restarts) throws Exception {
        mq.topic(name, 8, Map.of());
        String group = "g-" + name;
        if (pop) pop(name, group);
        Set<String> sent = ConcurrentHashMap.newKeySet();
        Set<String> done = ConcurrentHashMap.newKeySet();
        Set<String> failedOnce = ConcurrentHashMap.newKeySet();
        AtomicInteger popped = new AtomicInteger(), deliveries = new AtomicInteger();
        MessageListenerConcurrently l = (list, ctx) -> {
            deliveries.addAndGet(list.size());
            MessageExt first = list.get(0);
            if (first.getProperty(MessageConst.PROPERTY_POP_CK) != null) popped.incrementAndGet();
            if (body(first).endsWith("7") && failedOnce.add(body(first))) {
                ctx.setDelayLevelWhenNextConsume(1);
                ctx.setAckIndex(-1);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
            list.forEach(m -> done.add(body(m)));
            pause(2);
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        };
        DefaultMQPushConsumer c = start(group, name, "c0", pop, l);
        pause(3_000);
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
                        // not acknowledged: nothing is promised
                    }
                    pause(4);
                }
            }));
        }
        for (int round = 1; round <= 4; round++) {
            if (restarts) {
                pause(6_000);
                restart();
                pause(2_000);
            } else {
                DefaultMQPushConsumer extra = start(group, name, "c" + round, pop, l);
                pause(4_000);
                extra.shutdown();
                pause(2_000);
            }
        }
        pause(3_000);
        stop.set(true);
        for (Future<?> f : fs) f.get();
        long end = System.currentTimeMillis() + 150_000;
        while (System.currentTimeMillis() < end && !done.containsAll(sent)) pause(1_000);
        long missing = sent.stream().filter(s -> !done.contains(s)).count();
        List<String> sample = sent.stream().filter(s -> !done.contains(s)).limit(5).toList();
        c.shutdown();
        p.shutdown();
        pool.shutdown();
        return "pop mode=" + pop + " (pop deliveries " + popped + ") restarts=" + restarts + " sent=" + sent.size() + " never consumed=" + missing + " " + sample
                + " extra deliveries=" + (deliveries.get() - done.size());
    }

    /** 3000 delayed messages due 5 to 60 s ahead; the broker is restarted cleanly twice while they wait. */
    static String delayed(String name, boolean levels) throws Exception {
        mq.topic(name, 4, levels ? Map.of() : Map.of("+message.type", "DELAY"));
        Map<String, Long> due = new ConcurrentHashMap<>();
        Map<String, Long> arrived = new ConcurrentHashMap<>();
        AtomicInteger early = new AtomicInteger();
        DefaultMQPushConsumer c = start("g-" + name, name, "c0", false, (list, ctx) -> {
            for (MessageExt m : list) {
                Long d = due.get(body(m));
                if (d != null && System.currentTimeMillis() < d - 1_000) early.incrementAndGet();
                arrived.putIfAbsent(body(m), System.currentTimeMillis());
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        DefaultMQProducer p = mq.producer("p-" + name);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int n = 0; n < 8; n++) {
            int t = n;
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 375; i++) {
                    String id = t + ":" + i;
                    Message m = message(name, id);
                    long at;
                    if (levels) {
                        int level = 2 + ThreadLocalRandom.current().nextInt(4); // 5 s, 10 s, 30 s, 1 min
                        m.setDelayTimeLevel(level);
                        at = System.currentTimeMillis() + new long[] {5_000, 10_000, 30_000, 60_000}[level - 2];
                    } else {
                        at = System.currentTimeMillis() + 5_000 + ThreadLocalRandom.current().nextInt(55_000);
                        m.setDeliverTimeMs(at);
                    }
                    due.put(id, at);
                    try {
                        if (p.send(m).getSendStatus() != SendStatus.SEND_OK) due.remove(id);
                    } catch (Exception e) {
                        due.remove(id);
                    }
                }
            }));
        }
        for (Future<?> f : fs) f.get();
        pause(7_000);
        restart();
        pause(15_000);
        restart();
        long end = System.currentTimeMillis() + 150_000;
        while (System.currentTimeMillis() < end && !arrived.keySet().containsAll(due.keySet())) pause(1_000);
        long missing = due.keySet().stream().filter(k -> !arrived.containsKey(k)).count();
        c.shutdown();
        p.shutdown();
        pool.shutdown();
        return (levels ? "delay levels" : "timer messages") + " accepted=" + due.size() + " never delivered=" + missing + " early by over 1 s=" + early;
    }

    /** 400 transactions left undecided; the broker restarts; the check then commits all of them. */
    static String transaction(String name) throws Exception {
        mq.topic(name, 4, Map.of("+message.type", "TRANSACTION"));
        Set<String> got = ConcurrentHashMap.newKeySet();
        Set<String> sent = ConcurrentHashMap.newKeySet();
        DefaultMQPushConsumer c = start("g-" + name, name, "c0", false, (list, ctx) -> {
            list.forEach(m -> got.add(body(m)));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        TransactionMQProducer p = new TransactionMQProducer("tp-" + name);
        p.setNamesrvAddr(mq.namesrv);
        p.setSendMsgTimeout(10_000);
        p.setTransactionListener(new TransactionListener() {
            @Override
            public LocalTransactionState executeLocalTransaction(Message m, Object arg) {
                return LocalTransactionState.UNKNOW;
            }

            @Override
            public LocalTransactionState checkLocalTransaction(MessageExt m) {
                return LocalTransactionState.COMMIT_MESSAGE;
            }
        });
        p.start();
        for (int i = 0; i < 400; i++) {
            if (p.sendMessageInTransaction(message(name, "x" + i), null).getSendStatus() == SendStatus.SEND_OK) sent.add("x" + i);
        }
        restart();
        long end = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < end && !got.containsAll(sent)) pause(1_000);
        c.shutdown();
        p.shutdown();
        return "undecided at restart=" + sent.size() + " delivered after commit=" + got.size();
    }
}
