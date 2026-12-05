package com.example;

import jakarta.jms.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Transacted producers and consumers that commit, roll back and drop their connections at random. Every message of a
 * committed send must be consumed in exactly one committed transaction; no message of a rolled back or abandoned one
 * may ever be seen. -Dqueue=standard|priority|sorted|grouped, -Dstore=Derby, -Drestart=true (Derby: the broker is
 * stopped and started again in the middle).
 */
public final class Conserve {
    static final int PRODUCERS = 6, CONSUMERS = 6;

    public static void main(String[] args) throws Exception {
        int seconds = Integer.getInteger("seconds", 40);
        String kind = System.getProperty("queue", "standard");
        String def = switch (kind) {
            case "priority" -> "{'name':'q','type':'priority','priorities':10,'durable':true}";
            case "sorted" -> "{'name':'q','type':'sorted','sortKey':'k','durable':true}";
            case "grouped" -> "{'name':'q','type':'standard','messageGroupType':'STANDARD','durable':true}";
            default -> "{'name':'q','type':'standard','durable':true}";
        };
        boolean persistent = !Broker.STORE.equals("Memory");
        Set<String> committed = ConcurrentHashMap.newKeySet(), doubtful = ConcurrentHashMap.newKeySet(), never = ConcurrentHashMap.newKeySet();
        Map<String, Integer> consumed = new ConcurrentHashMap<>();
        Set<String> ackDoubt = ConcurrentHashMap.newKeySet(), phantom = ConcurrentHashMap.newKeySet();
        Map<String, String> groupHolder = new ConcurrentHashMap<>();
        LongAdder groupClash = new LongAdder(), dropped = new LongAdder(), rollbacks = new LongAdder();
        try (Broker broker = new Broker(def)) {
            AtomicBoolean produce = new AtomicBoolean(true), consume = new AtomicBoolean(true);
            var pool = Executors.newCachedThreadPool();
            List<Future<?>> producers = new ArrayList<>(), consumers = new ArrayList<>();
            for (int p = 0; p < PRODUCERS; p++) {
                int id = p;
                producers.add(pool.submit(() -> {
                    var r = new Random(id);
                    int n = 0;
                    while (produce.get()) {
                        try (Connection c = broker.connect("jms.requestTimeout=10000")) {
                            Session s = c.createSession(true, Session.SESSION_TRANSACTED);
                            MessageProducer out = s.createProducer(s.createQueue("q"));
                            out.setDeliveryMode(persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT);
                            while (produce.get()) {
                                List<String> batch = new ArrayList<>();
                                for (int i = 1 + r.nextInt(5); i > 0; i--) {
                                    String key = id + ":" + n++;
                                    batch.add(key);
                                    var m = s.createTextMessage(key);
                                    m.setStringProperty("k", Integer.toString(r.nextInt(1000)));
                                    m.setStringProperty("JMSXGroupID", "g" + r.nextInt(8));
                                    out.send(m, out.getDeliveryMode(), r.nextInt(10), 0);
                                }
                                int what = r.nextInt(100);
                                if (what < 70) {
                                    doubtful.addAll(batch);
                                    s.commit();
                                    committed.addAll(batch);
                                    doubtful.removeAll(batch);
                                } else if (what < 95) {
                                    never.addAll(batch);
                                    s.rollback();
                                    rollbacks.increment();
                                } else {
                                    never.addAll(batch);
                                    dropped.increment();
                                    break; // close the connection with the transaction open
                                }
                            }
                        } catch (Exception e) {
                            pause(200);
                        }
                    }
                }));
            }
            for (int k = 0; k < CONSUMERS; k++) {
                int id = k;
                consumers.add(pool.submit(() -> {
                    var r = new Random(100 + id);
                    while (consume.get()) {
                        Set<String> mine = new HashSet<>();
                        try (Connection c = broker.connect("jms.requestTimeout=10000&jms.prefetchPolicy.all=" + (1 + r.nextInt(50)))) {
                            Session s = c.createSession(true, Session.SESSION_TRANSACTED);
                            MessageConsumer in = s.createConsumer(s.createQueue("q"));
                            while (consume.get()) {
                                List<String> batch = new ArrayList<>();
                                for (int i = 1 + r.nextInt(5); i > 0; i--) {
                                    var m = (TextMessage) in.receive(200);
                                    if (m == null) break;
                                    batch.add(m.getText());
                                    if (never.contains(m.getText())) phantom.add(m.getText());
                                    if (kind.equals("grouped")) {
                                        String g = m.getStringProperty("JMSXGroupID");
                                        String holder = groupHolder.putIfAbsent(g, "c" + id);
                                        if (holder != null && !holder.equals("c" + id)) groupClash.increment();
                                        else mine.add(g);
                                    }
                                }
                                int what = r.nextInt(100);
                                mine.forEach(g -> groupHolder.remove(g, "c" + id));
                                mine.clear();
                                if (what < 75) {
                                    ackDoubt.addAll(batch);
                                    s.commit();
                                    batch.forEach(x -> consumed.merge(x, 1, Integer::sum));
                                    ackDoubt.removeAll(batch);
                                } else if (what < 97) {
                                    s.rollback();
                                    rollbacks.increment();
                                } else {
                                    dropped.increment();
                                    break;
                                }
                            }
                        } catch (Exception e) {
                            pause(200);
                        } finally {
                            mine.forEach(g -> groupHolder.remove(g, "c" + id));
                        }
                    }
                }));
            }
            var progress = Executors.newSingleThreadScheduledExecutor();
            progress.scheduleAtFixedRate(() -> System.out.println("progress committed=" + committed.size() + " consumed=" + consumed.size()
                    + " producing=" + produce.get()), 10, 10, TimeUnit.SECONDS);
            if (Boolean.getBoolean("restart")) {
                for (int i = 0; i < 3; i++) {
                    pause(seconds * 250L);
                    broker.stop();
                    broker.start();
                    System.out.println("RESULT restarted the broker");
                }
                pause(seconds * 250L);
            } else {
                pause(seconds * 1000L);
            }
            produce.set(false);
            for (var f : producers) f.get(60, TimeUnit.SECONDS);
            int last = -1;
            while (consumed.size() != last) { // until nothing more arrives for 5 s
                last = consumed.size();
                pause(5000);
            }
            consume.set(false);
            progress.shutdownNow();
            for (var f : consumers) f.get(60, TimeUnit.SECONDS);
            pool.shutdown();
        }
        long lost = committed.stream().filter(x -> !consumed.containsKey(x) && !ackDoubt.contains(x)).count();
        long twice = consumed.entrySet().stream().filter(e -> e.getValue() > 1).count();
        System.out.println("RESULT queue=" + kind + " store=" + Broker.STORE + ": committed sends=" + committed.size() + " consumed=" + consumed.size()
                + " lost=" + lost + " consumed in two committed transactions=" + twice + " seen though never committed=" + phantom.size()
                + " group held by two consumers=" + groupClash + " (rollbacks=" + rollbacks + " dropped connections=" + dropped
                + " sends in doubt=" + doubtful.size() + " acks in doubt=" + ackDoubt.size() + ")");
        System.exit(0);
    }

    static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
