package com.example;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.paho.client.mqttv3.*;

/** No async-test-lib: is every publish the broker acknowledged delivered to a subscriber that is owed it? */
public final class Plain {
    static final int PUBLISHERS = 8;

    public static void main(String[] args) throws Exception {
        try (Mq mq = Mq.start()) {
            for (int run = 0; run < 3; run++) {
                online(mq, run, 1, false);
                online(mq, run, 2, false);
                online(mq, run, 1, true);
                offline(mq, run, 1);
                offline(mq, run, 2);
                reconnecting(mq, run, 1, 1);
                reconnecting(mq, run, 2, 1);
                reconnecting(mq, run, 1, PUBLISHERS);
                takeover(mq, run);
            }
        }
        System.exit(0);
    }

    /** What a subscriber saw. */
    static final class Seen implements MqttCallback {
        final ConcurrentHashMap<String, Integer> count = new ConcurrentHashMap<>();

        public void messageArrived(String topic, MqttMessage m) {
            count.merge(new String(m.getPayload(), StandardCharsets.UTF_8), 1, Integer::sum);
        }

        public void connectionLost(Throwable cause) {}

        public void deliveryComplete(IMqttDeliveryToken token) {}
    }

    static void online(Mq mq, int run, int qos, boolean sharedPublisher) throws Exception {
        String topic = "on/" + run + "/" + qos + sharedPublisher;
        Seen seen = new Seen();
        MqttClient sub = mq.client("sub-" + topic);
        sub.setCallback(seen);
        sub.connect(Mq.options(true));
        sub.subscribe(topic, qos);
        Set<String> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        publish(mq, topic, qos, PUBLISHERS, 200, sharedPublisher, acked, errors, 0);
        settle(seen, acked);
        sub.disconnect();
        report("online qos=" + qos + " sharedPublisher=" + sharedPublisher, acked, seen, errors, "");
    }

    /** The subscriber has a persistent session and is away while everything is published. */
    static void offline(Mq mq, int run, int qos) throws Exception {
        String topic = "off/" + run + "/" + qos;
        Seen seen = new Seen();
        MqttClient sub = mq.client("sub-" + topic);
        sub.setCallback(seen);
        sub.connect(Mq.options(false));
        sub.subscribe(topic, qos);
        sub.disconnect();
        Set<String> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        publish(mq, topic, qos, PUBLISHERS, 200, false, acked, errors, 0);
        sub.connect(Mq.options(false));
        settle(seen, acked);
        sub.disconnect();
        report("offline qos=" + qos, acked, seen, errors, "");
    }

    /** The persistent subscriber keeps leaving and coming back while publishers run. */
    static void reconnecting(Mq mq, int run, int qos, int publishers) throws Exception {
        String topic = "re/" + run + "/" + qos + "/" + publishers;
        Seen seen = new Seen();
        MqttClient sub = mq.client("sub-" + topic);
        sub.setCallback(seen);
        sub.connect(Mq.options(false));
        sub.subscribe(topic, qos);
        Set<String> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger cycles = new AtomicInteger();
        Thread flapping = new Thread(() -> {
            Random random = new Random(run);
            while (!done.get()) {
                try {
                    Thread.sleep(random.nextInt(60));
                    sub.disconnect();
                    Thread.sleep(random.nextInt(30));
                    sub.connect(Mq.options(false));
                    cycles.incrementAndGet();
                } catch (Exception e) {
                    errors.merge("subscriber " + brief(e), 1, Integer::sum);
                    Plain.pause(50);
                }
            }
        });
        flapping.start();
        publish(mq, topic, qos, publishers, 1600 / publishers, false, acked, errors, 4);
        done.set(true);
        flapping.join();
        // One last clean cycle, so anything still queued for the session is flushed.
        if (sub.isConnected()) sub.disconnect();
        pause(500);
        sub.connect(Mq.options(false));
        settle(seen, acked);
        sub.disconnect();
        report("reconnecting qos=" + qos + " publishers=" + publishers, acked, seen, errors, " cycles=" + cycles);
    }

    /** Many connections claim one client id at once; the one left must receive, and only it. */
    static void takeover(Mq mq, int run) throws Exception {
        int rounds = 40;
        int more = 0;
        int none = 0;
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        long deadline = System.nanoTime() + 90_000_000_000L;
        for (int r = 0; r < rounds; r++) {
            if (System.nanoTime() > deadline) {
                rounds = r;
                break;
            }
            String id = "same-" + run + "-" + r;
            List<MqttClient> clients = new ArrayList<>();
            for (int i = 0; i < 4; i++) clients.add(mq.client(id));
            parallel(4, i -> {
                try {
                    clients.get(i).connect(Mq.options(true));
                } catch (MqttException e) {
                    errors.merge("connect " + brief(e), 1, Integer::sum);
                }
            });
            pause(150);
            long alive = clients.stream().filter(MqttClient::isConnected).count();
            if (alive > 1) more++;
            if (alive == 0) none++;
            for (MqttClient c : clients) {
                try {
                    if (c.isConnected()) c.disconnect();
                    c.close(true);
                } catch (MqttException e) {
                    errors.merge("close " + brief(e), 1, Integer::sum);
                }
            }
        }
        System.out.println("takeover rounds=" + rounds + " withMoreThanOneConnected=" + more + " withNone=" + none + " " + errors);
    }

    static void publish(Mq mq, String topic, int qos, int publishers, int each, boolean shared, Set<String> acked,
            Map<String, Integer> errors, int gapMillis) throws Exception {
        MqttClient common = mq.client("pub-" + topic);
        common.connect(Mq.options(true));
        parallel(publishers, p -> {
            try {
                MqttClient c = common;
                if (!shared) {
                    c = mq.client("pub-" + topic + "-" + p);
                    c.connect(Mq.options(true));
                }
                for (int i = 0; i < each; i++) {
                    String body = p + ":" + i;
                    try {
                        Mq.send(c, topic, body, qos);
                        acked.add(body);
                    } catch (MqttException e) {
                        errors.merge("publish " + brief(e), 1, Integer::sum);
                    }
                    if (gapMillis > 0) pause(gapMillis);
                }
                if (!shared) c.disconnect();
            } catch (MqttException e) {
                errors.merge("publisher " + brief(e), 1, Integer::sum);
            }
        });
        common.disconnect();
    }

    /** Waits until everything owed has arrived, or nothing new has for five seconds. */
    static void settle(Seen seen, Set<String> acked) {
        int last = -1;
        long since = System.nanoTime();
        while (!seen.count.keySet().containsAll(acked)) {
            if (seen.count.size() != last) {
                last = seen.count.size();
                since = System.nanoTime();
            } else if (System.nanoTime() - since > 5_000_000_000L) {
                break;
            }
            pause(50);
        }
        pause(300);
    }

    static void report(String label, Set<String> acked, Seen seen, Map<String, Integer> errors, String extra) {
        long missing = acked.stream().filter(b -> !seen.count.containsKey(b)).count();
        long twice = seen.count.values().stream().filter(n -> n > 1).count();
        System.out.println(label + ": acked=" + acked.size() + " delivered=" + seen.count.size() + " ackedNeverDelivered=" + missing
                + " deliveredMoreThanOnce=" + twice + extra + " " + errors);
    }

    interface Body {
        void run(int i);
    }

    static void parallel(int n, Body body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CyclicBarrier start = new CyclicBarrier(n);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int me = i;
            fs.add(pool.submit(() -> {
                start.await();
                body.run(me);
                return null;
            }));
        }
        for (Future<?> f : fs) f.get(300, TimeUnit.SECONDS);
        pool.shutdown();
    }

    static String brief(Throwable e) {
        String m = String.valueOf(e.getMessage()) + (e.getCause() == null ? "" : " / " + e.getCause().getClass().getSimpleName());
        return m.length() > 80 ? m.substring(0, 80) : m;
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
