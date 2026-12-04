package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.paho.client.mqttv3.MqttClient;

/**
 * A persistent subscriber leaves and comes back under a gentle load: one publisher, one message every few
 * milliseconds, absences of at most 15 ms, so the broker never holds more than a handful for it.
 */
public final class Flap {
    public static void main(String[] args) throws Exception {
        int runs = args.length > 0 ? Integer.parseInt(args[0]) : 3;
        try (Mq mq = Mq.start()) {
            for (int run = 0; run < runs; run++) {
                for (int qos : new int[] {1, 2}) {
                    flap(mq, run, qos, true);
                    flap(mq, run, qos, false);
                }
            }
        }
        System.exit(0);
    }

    static void flap(Mq mq, int run, int qos, boolean flapping) throws Exception {
        String topic = "f/" + run + "/" + qos + "/" + flapping;
        Plain.Seen seen = new Plain.Seen();
        MqttClient sub = mq.client("sub-" + run + "-" + qos + "-" + flapping);
        sub.setCallback(seen);
        sub.connect(Mq.options(false));
        sub.subscribe(topic, qos);
        Set<String> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger cycles = new AtomicInteger();
        Thread t = new Thread(() -> {
            Random random = new Random(run);
            while (!done.get()) {
                try {
                    Thread.sleep(40 + random.nextInt(60));
                    sub.disconnect();
                    Thread.sleep(random.nextInt(15));
                    sub.connect(Mq.options(false));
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
        if (sub.isConnected()) sub.disconnect();
        Plain.pause(500);
        sub.connect(Mq.options(false));
        Plain.settle(seen, acked);
        sub.disconnect();
        Plain.report("FLAP qos=" + qos + " subscriberReconnects=" + flapping, acked, seen, errors, " cycles=" + cycles);
    }
}
