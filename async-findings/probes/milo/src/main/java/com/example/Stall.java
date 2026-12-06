package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/**
 * A subscription with nothing happening on it. The connection is cut once, the client reconnects, and one event is fired
 * {@code -Dafter} ms after the session is active again. How long until it arrives?
 * -Dtrials=10 -Dcut=true -Ddown=300 -Dafter=2000 -Dinterval=100 (publishing interval, ms) -Ddata=false (true: a write to a
 * monitored variable instead of an event)
 */
public final class Stall {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 10), down = Integer.getInteger("down", 300), after = Integer.getInteger("after", 2000);
        boolean cut = Boolean.parseBoolean(System.getProperty("cut", "true"));
        var took = new ArrayList<Long>();
        try (var opc = new Opc(); var proxy = new Proxy(opc.port)) {
            var client = opc.client(proxy.port());
            var received = new Events.Received();
            var subscription = Events.subscribe(client, received);
            boolean data = Boolean.getBoolean("data");
            var node = opc.namespace.variable("level", new Variant("start"));
            if (data) {
                var item = OpcUaMonitoredItem.newDataItem(node.getNodeId());
                item.setDataValueListener((i, value) -> received.count.merge(String.valueOf(value.value().value()), 1, Integer::sum));
                subscription.addMonitoredItem(item);
                subscription.synchronizeMonitoredItems();
            }
            var active = new Semaphore(0);
            client.addSessionActivityListener(new SessionActivityListener() {
                @Override
                public void onSessionActive(UaSession s) {
                    active.release();
                }
            });
            for (int k = 0; k < trials; k++) {
                Thread.sleep(3000);
                if (cut) {
                    active.drainPermits();
                    proxy.down = true;
                    proxy.cut();
                    Thread.sleep(down);
                    proxy.down = false;
                    if (!active.tryAcquire(60, TimeUnit.SECONDS)) throw new AssertionError("no reconnect");
                }
                Thread.sleep(after);
                String id = "k" + k + "-0";
                long watchdogs = received.watchdog.sum();
                long start = System.nanoTime();
                if (data) node.setValue(new DataValue(new Variant(id)));
                else opc.fire(id);
                while (!received.count.containsKey(id) && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(90)) Thread.sleep(5);
                long ms = received.count.containsKey(id) ? (System.nanoTime() - start) / 1_000_000 : -1;
                took.add(ms);
                System.out.println("RESULT   trial " + k + ": delivered after " + ms + " ms, watchdog fired " + (received.watchdog.sum() - watchdogs)
                        + " times meanwhile, lost callbacks so far " + received.lost);
            }
        }
        System.out.println("RESULT cut=" + cut + " down=" + down + " after=" + after + " trials=" + trials + " over1s=" + took.stream().filter(m -> m < 0 || m > 1000).count()
                + " max=" + Collections.max(took) + " ms");
        System.exit(0);
    }
}
