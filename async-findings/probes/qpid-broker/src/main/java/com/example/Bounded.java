package com.example;

import jakarta.jms.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Queues that bound what they keep, under concurrent producers. A last value queue must keep, for every key, the last
 * message its only producer committed. A ring queue of N must hold N messages, each producer's being its latest ones.
 * A REJECT queue of N must never hold more than N.
 */
public final class Bounded {
    static final int PRODUCERS = 8, KEYS = 40, LIMIT = 100;

    public static void main(String[] args) throws Exception {
        int rounds = Integer.getInteger("rounds", 30);
        StringBuilder defs = new StringBuilder();
        for (int r = 0; r < rounds; r++) {
            defs.append("{'name':'lvq").append(r).append("','type':'lvq','lvqKey':'k'},");
            defs.append("{'name':'ring").append(r).append("','type':'standard','overflowPolicy':'RING','maximumQueueDepthMessages':").append(LIMIT).append("},");
            defs.append("{'name':'rej").append(r).append("','type':'standard','overflowPolicy':'REJECT','maximumQueueDepthMessages':").append(LIMIT).append("},");
        }
        var pool = Executors.newFixedThreadPool(PRODUCERS);
        int lvqBad = 0, ringBad = 0, rejBad = 0, rejMax = 0;
        try (Broker broker = new Broker(defs.substring(0, defs.length() - 1))) {
            List<Connection> connections = new ArrayList<>();
            for (int p = 0; p < PRODUCERS; p++) connections.add(broker.connect("jms.forceSyncSend=true"));
            Connection reader = broker.connect();
            for (int r = 0; r < rounds; r++) {
                for (String kind : new String[] {"lvq", "ring", "rej"}) {
                    String name = kind + r;
                    var last = new ConcurrentHashMap<String, Integer>();
                    var go = new CountDownLatch(1);
                    List<Future<?>> fs = new ArrayList<>();
                    LongAdder accepted = new LongAdder();
                    for (int p = 0; p < PRODUCERS; p++) {
                        int id = p;
                        fs.add(pool.submit(() -> {
                            boolean tx = id % 2 == 0;
                            Session s = connections.get(id).createSession(tx, tx ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE);
                            MessageProducer out = s.createProducer(s.createQueue(name));
                            out.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
                            go.await();
                            for (int n = 0; n < 150; n++) {
                                String key = "p" + id + "k" + (n % (KEYS / PRODUCERS));
                                var m = s.createTextMessage(id + ":" + n);
                                m.setStringProperty("k", key);
                                try {
                                    out.send(m);
                                    if (tx) s.commit();
                                    accepted.increment();
                                    last.put(key, n);
                                } catch (JMSException e) {
                                    if (tx) s.rollback();
                                }
                            }
                            s.close();
                            return null;
                        }));
                    }
                    go.countDown();
                    for (var f : fs) f.get(60, TimeUnit.SECONDS);
                    Session s = reader.createSession(false, Session.AUTO_ACKNOWLEDGE);
                    List<Message> got = new ArrayList<>();
                    var in = s.createConsumer(s.createQueue(name));
                    for (var m = in.receive(300); m != null; m = in.receive(300)) got.add(m);
                    s.close();
                    if (kind.equals("lvq")) {
                        Map<String, List<Integer>> byKey = new HashMap<>();
                        for (Message m : got) byKey.computeIfAbsent(m.getStringProperty("k"), x -> new ArrayList<>()).add(Integer.parseInt(((TextMessage) m).getText().split(":")[1]));
                        boolean bad = byKey.size() != last.size();
                        for (var e : last.entrySet()) bad |= !List.of(e.getValue()).equals(byKey.get(e.getKey()));
                        if (bad) {
                            lvqBad++;
                            System.out.println("RESULT lvq round " + r + ": held " + got.size() + " for " + last.size() + " keys");
                        }
                    } else if (kind.equals("ring")) {
                        boolean bad = got.size() != LIMIT;
                        Map<Integer, List<Integer>> by = new HashMap<>();
                        for (Message m : got) {
                            String[] t = ((TextMessage) m).getText().split(":");
                            by.computeIfAbsent(Integer.parseInt(t[0]), x -> new ArrayList<>()).add(Integer.parseInt(t[1]));
                        }
                        for (var v : by.values()) {
                            for (int i = 0; i < v.size(); i++) bad |= v.get(i) != 150 - v.size() + i;
                        }
                        if (bad) {
                            ringBad++;
                            System.out.println("RESULT ring round " + r + ": held " + got.size() + " " + by);
                        }
                    } else {
                        rejMax = Math.max(rejMax, got.size());
                        if (got.size() > LIMIT || got.size() != accepted.intValue()) {
                            rejBad++;
                            if (rejBad <= 5) System.out.println("RESULT reject round " + r + ": limit " + LIMIT + ", sends that succeeded " + accepted + ", held " + got.size());
                        }
                    }
                }
            }
        }
        System.out.println("RESULT bad rounds of " + rounds + ": last value queue " + lvqBad + ", ring queue " + ringBad + ", reject queue " + rejBad + " (most held " + rejMax + ", limit " + LIMIT + ")");
        System.exit(0);
    }
}
