package com.example;

import java.util.*;
import java.util.concurrent.*;
import org.eclipse.paho.client.mqttv3.MqttClient;

/** The smallest statement of the loss: one publisher, one persistent subscriber that is away. */
public final class Offline {
    public static void main(String[] args) throws Exception {
        try (Mq mq = Mq.start()) {
            for (int qos : new int[] {1, 2}) {
                for (int n : new int[] {10, 32, 33, 100, 1000}) {
                    String topic = "o/" + qos + "/" + n;
                    Plain.Seen seen = new Plain.Seen();
                    MqttClient sub = mq.client("sub-" + qos + "-" + n);
                    sub.setCallback(seen);
                    sub.connect(Mq.options(false));
                    sub.subscribe(topic, qos);
                    sub.disconnect();
                    Set<String> acked = ConcurrentHashMap.newKeySet();
                    Map<String, Integer> errors = new ConcurrentSkipListMap<>();
                    Plain.publish(mq, topic, qos, 1, n, false, acked, errors, 0);
                    sub.connect(Mq.options(false));
                    Plain.settle(seen, acked);
                    sub.disconnect();
                    Plain.report("OFFLINE qos=" + qos + " published=" + n, acked, seen, errors, "");
                }
            }
        }
        System.exit(0);
    }
}
