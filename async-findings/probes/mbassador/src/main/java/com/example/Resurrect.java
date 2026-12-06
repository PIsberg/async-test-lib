package com.example;

import java.lang.ref.WeakReference;
import java.util.concurrent.*;

/**
 * While one publication is inside a handler, a weakly held listener is collected, another publication cleans it out, and
 * a third listener is unsubscribed. Does the unsubscribed listener stay unsubscribed? Public API only.
 * {@code -Dcollect=false} keeps the weak listener alive (control).
 */
public final class Resurrect {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Boolean.parseBoolean(System.getProperty("collect", "true"))));
        System.exit(0);
    }

    public static String run(boolean collect) throws Exception {
        var bus = Buses.create();
        var inHandler = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        // subscribed oldest first; delivery goes newest first: slow, middle, target
        var target = new Listener("target", m -> { });
        var middle = new Listener[] {new Listener("middle", m -> { })};
        var slow = new Listener("slow", m -> {
            if (m.equals("first")) {
                inHandler.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        bus.subscribe(target);
        bus.subscribe(middle[0]);
        bus.subscribe(slow);
        var publisher = new Thread(() -> bus.publish("first"));
        publisher.start();
        inHandler.await();
        var weak = new WeakReference<>(middle[0]);
        if (collect) {
            middle[0] = null;
            for (int i = 0; i < 200 && weak.get() != null; i++) {
                System.gc();
                Thread.sleep(10);
            }
        }
        bus.publish("second");
        boolean unsubscribed = bus.unsubscribe(target);
        release.countDown();
        publisher.join();
        bus.publish("third");
        bus.publish("fourth");
        boolean again = bus.unsubscribe(target);
        bus.publish("fifth");
        bus.shutdown();
        return (collect ? "weak listener collected" : "control") + ": unsubscribe returned " + unsubscribed + ", the unsubscribed listener then received " + target.received
                + "; unsubscribing it again returned " + again;
    }
}
