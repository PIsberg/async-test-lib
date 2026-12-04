package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Flap, with the subscriber on a bare socket (see RawSub). The publisher is still Paho. */
public final class RawFlap {
    public static void main(String[] args) throws Exception {
        try (Mq mq = Mq.start()) {
            int port = Integer.parseInt(mq.url.substring(mq.url.lastIndexOf(':') + 1));
            for (int run = 0; run < 3; run++) {
                for (int qos : new int[] {1, 2}) {
                    flap(mq, port, run, qos, true);
                    flap(mq, port, run, qos, false);
                }
            }
        }
        System.exit(0);
    }

    static void flap(Mq mq, int port, int run, int qos, boolean flapping) throws Exception {
        String topic = "r/" + run + "/" + qos + "/" + flapping;
        RawSub sub = new RawSub(port, "raw-" + run + "-" + qos + "-" + flapping);
        sub.connect();
        sub.subscribe(topic, qos);
        Thread.sleep(300);
        Set<String> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger cycles = new AtomicInteger();
        AtomicBoolean connected = new AtomicBoolean(true);
        Thread t = new Thread(() -> {
            Random random = new Random(run);
            while (!done.get()) {
                try {
                    Thread.sleep(40 + random.nextInt(60));
                    sub.disconnect();
                    connected.set(false);
                    Thread.sleep(random.nextInt(15));
                    sub.connect();
                    connected.set(true);
                    cycles.incrementAndGet();
                } catch (Exception e) {
                    errors.merge("subscriber " + Plain.brief(e), 1, Integer::sum);
                    Plain.pause(50);
                }
            }
        });
        if (flapping) t.start();
        Plain.publish(mq, topic, qos, 1, 600, false, acked, errors, 8);
        done.set(true);
        t.join();
        if (connected.get()) sub.disconnect();
        Thread.sleep(500);
        sub.connect();
        int last = -1;
        while (sub.count.size() != last) {
            last = sub.count.size();
            Thread.sleep(15_000); // longer than the broker's 5 s in-flight resend
        }
        sub.disconnect();
        long missing = acked.stream().filter(b -> !sub.count.containsKey(b)).count();
        System.out.println("RAW qos=" + qos + " subscriberReconnects=" + flapping + ": acked=" + acked.size() + " delivered=" + sub.count.size()
                + " ackedNeverDelivered=" + missing + " cycles=" + cycles + " " + errors);
    }
}
