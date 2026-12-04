package com.example;

import org.eclipse.paho.client.mqttv3.MqttClient;
import java.util.*;
import java.util.concurrent.*;

/** Are the missing messages lost, or only held back? Counts again after a long wait, a nudge and reconnects. */
public final class Diag {
    public static void main(String[] args) throws Exception {
        int publishers = Integer.parseInt(args.length > 0 ? args[0] : "8");
        int each = Integer.parseInt(args.length > 1 ? args[1] : "200");
        boolean offline = args.length > 2 && args[2].equals("offline");
        try (Mq mq = Mq.start()) {
            String topic = "diag";
            Plain.Seen seen = new Plain.Seen();
            MqttClient sub = mq.client("sub");
            sub.setCallback(seen);
            sub.connect(Mq.options(false));
            sub.subscribe(topic, 1);
            if (offline) sub.disconnect();
            Set<String> acked = ConcurrentHashMap.newKeySet();
            Map<String, Integer> errors = new ConcurrentSkipListMap<>();
            long started = System.nanoTime();
            Plain.publish(mq, topic, 1, publishers, each, false, acked, errors, 0);
            System.out.println("RESULT publishers=" + publishers + " each=" + each + " offline=" + offline + " published in "
                    + (System.nanoTime() - started) / 1_000_000 + " ms, acked=" + acked.size() + " " + errors);
            if (offline) sub.connect(Mq.options(false));
            Plain.settle(seen, acked);
            System.out.println("RESULT after first quiet: delivered=" + seen.count.size());
            Thread.sleep(30_000);
            System.out.println("RESULT after 30 s more: delivered=" + seen.count.size());
            MqttClient nudge = mq.client("nudge");
            nudge.connect(Mq.options(true));
            Mq.send(nudge, topic, "nudge", 1);
            Thread.sleep(3_000);
            System.out.println("RESULT after one more publish: delivered=" + seen.count.size() + " nudgeArrived=" + seen.count.containsKey("nudge"));
            for (int i = 0; i < 5; i++) {
                sub.disconnect();
                Thread.sleep(300);
                sub.connect(Mq.options(false));
                Thread.sleep(2_000);
            }
            long missing = acked.stream().filter(b -> !seen.count.containsKey(b)).count();
            System.out.println("RESULT after 5 reconnects: delivered=" + seen.count.size() + " ackedStillMissing=" + missing);
            sub.disconnect();
            nudge.disconnect();
        }
        System.exit(0);
    }
}
