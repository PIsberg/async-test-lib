package com.example;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.*;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;

/**
 * Server threads fire events; one client subscribes to them with a queue far larger than what can be waiting. Every event
 * must arrive once, in the order its thread fired it, unless the client is told that data was lost.
 * -Dthreads=8 -Devents=5000 (per thread) -Dpace=200 (microseconds between a thread's events) -Dcut=0 (milliseconds between
 * connection cuts, 0: never) -Ddown=300 (milliseconds the connection stays refused)
 */
public final class Events {
    public static final class Received implements OpcUaSubscription.SubscriptionListener {
        public final Map<String, Integer> count = new ConcurrentHashMap<>();
        public final Map<String, Integer> last = new ConcurrentHashMap<>();
        public final LongAdder outOfOrder = new LongAdder(), overflows = new LongAdder(), lost = new LongAdder(), watchdog = new LongAdder();
        public final Queue<String> notes = new ConcurrentLinkedQueue<>();

        @Override
        public void onEventReceived(OpcUaSubscription s, List<OpcUaMonitoredItem> items, List<Variant[]> fields) {
            for (Variant[] f : fields) {
                String text = String.valueOf(((LocalizedText) f[0].value()).text());
                if (text.startsWith("Event Queue")) {
                    overflows.increment();
                    continue;
                }
                count.merge(text, 1, Integer::sum);
                int dash = text.indexOf('-');
                if (dash > 0) {
                    Integer before = last.put(text.substring(0, dash), Integer.parseInt(text.substring(dash + 1)));
                    if (before != null && before > Integer.parseInt(text.substring(dash + 1))) outOfOrder.increment();
                }
            }
        }

        @Override
        public void onNotificationDataLost(OpcUaSubscription s) {
            lost.increment();
        }

        @Override
        public void onWatchdogTimerElapsed(OpcUaSubscription s) {
            watchdog.increment();
        }

        @Override
        public void onTransferFailed(OpcUaSubscription s, StatusCode status) {
            notes.add("transfer failed " + status);
        }

        @Override
        public void onStatusChanged(OpcUaSubscription s, StatusCode status) {
            notes.add("status changed " + status);
        }
    }

    public static OpcUaSubscription subscribe(OpcUaClient client, Received received) throws Exception {
        var subscription = new OpcUaSubscription(client, Integer.getInteger("interval", 100).doubleValue());
        subscription.setSubscriptionListener(received);
        subscription.create();
        var filter = new EventFilterBuilder().select(NodeIds.BaseEventType, new QualifiedName(0, "Message")).build();
        var item = OpcUaMonitoredItem.newEventItem(NodeIds.Server, filter);
        item.setQueueSize(uint(0xFFFF));
        subscription.addMonitoredItem(item);
        subscription.synchronizeMonitoredItems();
        if (!item.getCreateResult().map(StatusCode::isGood).orElse(false)) throw new AssertionError("item not created " + item.getCreateResult());
        return subscription;
    }

    /** Waits until the count has not grown for {@code quiet} seconds or reaches {@code want}. */
    public static void settle(Received r, int want, int quiet) throws InterruptedException {
        int before = -1;
        long since = System.nanoTime();
        while (r.count.size() < want) {
            if (r.count.size() != before) {
                before = r.count.size();
                since = System.nanoTime();
            } else if (System.nanoTime() - since > TimeUnit.SECONDS.toNanos(quiet)) return;
            Thread.sleep(100);
        }
    }

    private static void say(long t0, String what) {
        System.out.println("RESULT   +" + (System.nanoTime() - t0) / 1_000_000 + " ms " + what);
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), events = Integer.getInteger("events", 5000), pace = Integer.getInteger("pace", 1500);
        int cut = Integer.getInteger("cut", 0), down = Integer.getInteger("down", 300);
        try (var opc = new Opc(); var proxy = new Proxy(opc.port)) {
            var client = opc.client(proxy.port());
            var received = new Received();
            var subscription = subscribe(client, received);
            long t0 = System.nanoTime();
            boolean trace = Boolean.getBoolean("trace");
            if (trace) {
                client.addSessionActivityListener(new org.eclipse.milo.opcua.sdk.client.SessionActivityListener() {
                    @Override
                    public void onSessionActive(org.eclipse.milo.opcua.sdk.client.UaSession s) {
                        say(t0, "session active " + s.getSessionId().getIdentifier());
                    }

                    @Override
                    public void onSessionInactive(org.eclipse.milo.opcua.sdk.client.UaSession s) {
                        say(t0, "session inactive");
                    }
                });
                Thread.ofPlatform().daemon().start(() -> {
                    int before = 0;
                    boolean flowing = true;
                    while (true) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            return;
                        }
                        int now = received.count.size();
                        if ((now > before) != flowing) say(t0, (now > before ? "events arriving again, " : "no event in the last second, ") + now + " received, lost callbacks " + received.lost + ", watchdog " + received.watchdog);
                        flowing = now > before;
                        before = now;
                    }
                });
            }
            var workers = new ArrayList<Thread>();
            var running = new AtomicInteger(threads);
            for (int t = 0; t < threads; t++) {
                String me = "t" + t + "-";
                workers.add(Thread.ofPlatform().start(() -> {
                    for (int n = 0; n < events; n++) {
                        opc.fire(me + n);
                        for (long next = System.nanoTime() + pace * 1000L; System.nanoTime() < next; ) Thread.onSpinWait();
                    }
                    running.decrementAndGet();
                }));
            }
            int cuts = 0;
            while (cut > 0 && running.get() > 0) {
                Thread.sleep(cut);
                proxy.down = true;
                proxy.cut();
                if (trace) say(t0, "cut " + (cuts + 1));
                cuts++;
                Thread.sleep(down);
                proxy.down = false;
            }
            for (var w : workers) w.join();
            if (trace) say(t0, "all threads done, " + received.count.size() + " received");
            // events after the last cut, so that a gap at the end is noticed
            Thread.sleep(cut > 0 ? 3000 : 0);
            for (int n = 0; n < 20; n++) opc.fire("tail-" + n);
            int want = threads * events + 20;
            long fired = System.nanoTime();
            settle(received, want, Integer.getInteger("quiet", 90));
            System.out.println("RESULT   tail received " + received.count.keySet().stream().filter(k -> k.startsWith("tail-")).count() + "/20, waited "
                    + (System.nanoTime() - fired) / 1_000_000 + " ms for the last of it");
            long twice = received.count.values().stream().filter(c -> c > 1).count();
            var missing = new ArrayList<String>();
            for (int t = 0; t < threads; t++) for (int n = 0; n < events; n++) if (!received.count.containsKey("t" + t + "-" + n)) missing.add("t" + t + "-" + n);
            System.out.println("RESULT threads=" + threads + " fired=" + want + " cuts=" + cuts + " received=" + received.count.size() + " MISSING=" + missing.size()
                    + " twice=" + twice + " outOfOrder=" + received.outOfOrder + " queueOverflowEvents=" + received.overflows + " dataLostCallbacks=" + received.lost
                    + " watchdog=" + received.watchdog + " notes=" + received.notes.stream().limit(4).toList());
            if (!missing.isEmpty()) System.out.println("RESULT   missing " + missing.stream().limit(10).toList());
        }
        System.exit(0);
    }
}
