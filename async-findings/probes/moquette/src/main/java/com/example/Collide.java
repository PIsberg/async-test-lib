package com.example;

import java.util.*;
import org.eclipse.paho.client.mqttv3.MqttClient;

/**
 * One thing at a time, no race: a persistent subscriber reads N publishes, acknowledges none and drops
 * the connection. MQTT 3.1.1 section 4.4 owes them to it again when it reconnects. Then M new publishes
 * follow, and it acknowledges everything from the reconnect on.
 */
public final class Collide {
    public static void main(String[] args) throws Exception {
        try (Mq mq = Mq.start()) {
            int port = Integer.parseInt(mq.url.substring(mq.url.lastIndexOf(':') + 1));
            MqttClient pub = mq.client("pub");
            pub.connect(Mq.options(true));
            for (int qos : new int[] {1, 2}) {
                run(port, pub, qos, 1, 0, 0, false);
                run(port, pub, qos, 1, 1, 0, false);
                run(port, pub, qos, 1, 1, 0, true);
                run(port, pub, qos, 8, 0, 0, false);
                run(port, pub, qos, 8, 3, 0, false);
                run(port, pub, qos, 8, 8, 0, false);
                run(port, pub, qos, 8, 8, 6_000, false);
            }
            pub.disconnect();
        }
        System.exit(0);
    }

    static void run(int port, MqttClient pub, int qos, int unacked, int later, int awayMillis, boolean whileAway) throws Exception {
        String id = "c-" + qos + "-" + unacked + "-" + later + "-" + awayMillis + "-" + whileAway;
        RawSub sub = new RawSub(port, id);
        sub.acknowledge = false;
        sub.connect();
        sub.subscribe(id, qos);
        Thread.sleep(300);
        for (int i = 0; i < unacked; i++) Mq.send(pub, id, "old" + i, qos);
        await(sub, unacked, 5_000);
        String first = String.join(" ", sub.log);
        sub.disconnect();
        sub.log.clear();
        if (whileAway) for (int i = 0; i < later; i++) Mq.send(pub, id, "new" + i, qos);
        Thread.sleep(awayMillis);
        sub.acknowledge = true;
        sub.connect();
        long connected = System.nanoTime();
        if (!whileAway) for (int i = 0; i < later; i++) Mq.send(pub, id, "new" + i, qos);
        Thread.sleep(25_000);
        sub.disconnect();
        long redelivered = sub.log.stream().filter(s -> s.startsWith("old")).map(s -> s.substring(0, s.indexOf('#'))).distinct().count();
        System.out.println("COLLIDE qos=" + qos + " unacked=" + unacked + " newAfter=" + later + (whileAway ? " (published while away)" : "")
                + " awayMs=" + awayMillis + ": redelivered=" + redelivered + "/" + unacked + " lost=" + (unacked - redelivered));
        System.out.println("  first connection: " + first);
        System.out.println("  after reconnect, 25 s: " + String.join(" ", sub.log));
    }

    static void await(RawSub sub, int n, long millis) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (sub.log.size() < n && System.currentTimeMillis() < end) Thread.sleep(20);
    }
}
