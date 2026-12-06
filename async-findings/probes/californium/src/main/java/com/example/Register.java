package com.example;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapHandler;
import org.eclipse.californium.core.CoapObserveRelation;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.server.resources.CoapExchange;

/**
 * An observer registers while the resource changes once. Does the observer end up with the current value?
 * {@code -Dafter=true} makes the change only once the registration response has arrived (control).
 * {@code -Dtrials=1000 -DspreadMicros=2000}
 */
public final class Register {
    public static final class Value extends CoapResource {
        final AtomicInteger value = new AtomicInteger();

        public Value(String name) {
            super(name);
            setObservable(true);
        }

        @Override
        public void handleGET(CoapExchange exchange) {
            exchange.respond(Integer.toString(value.get()));
        }

        public void set(int v) {
            value.set(v);
            changed();
        }
    }

    public static final class Observer implements CoapHandler {
        public volatile int seen = -1;
        public final CountDownLatch first = new CountDownLatch(1);

        @Override
        public void onLoad(CoapResponse response) {
            seen = Integer.parseInt(response.getResponseText());
            first.countDown();
        }

        @Override
        public void onError() {
            seen = -2;
        }
    }

    static int late;

    /** One trial: returns true if the observer still holds the old value ten seconds after the change. */
    public static boolean trial(Coap coap, Value resource, boolean after, int spreadMicros) throws Exception {
        var client = new CoapClient(coap.base + resource.getName());
        var observer = new Observer();
        int next = resource.value.get() + 1;
        var go = new CountDownLatch(1);
        long delay = ThreadLocalRandom.current().nextLong(spreadMicros * 1000L);
        var changer = new Thread(() -> {
            try {
                if (after) {
                    observer.first.await(5, TimeUnit.SECONDS);
                } else {
                    go.await();
                    long until = System.nanoTime() + delay;
                    while (System.nanoTime() < until) Thread.onSpinWait();
                }
                resource.set(next);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        changer.start();
        go.countDown();
        CoapObserveRelation relation = client.observe(observer);
        changer.join();
        observer.first.await(5, TimeUnit.SECONDS);
        for (int i = 0; i < 100 && observer.seen != next; i++) Thread.sleep(2);
        boolean stale = observer.seen != next;
        if (stale) {
            // longer than the 2 to 3 s after which an unacknowledged notification is retransmitted
            for (int i = 0; i < 100 && observer.seen != next; i++) Thread.sleep(100);
            if (observer.seen == next) late++;
            stale = observer.seen != next;
        }
        relation.proactiveCancel();
        return stale;
    }

    public static void main(String[] args) throws Exception {
        boolean after = Boolean.getBoolean("after");
        int trials = Integer.getInteger("trials", 1000);
        int spread = Integer.getInteger("spreadMicros", 2000);
        var resource = new Value("value");
        var coap = new Coap(resource);
        int stale = 0;
        for (int i = 0; i < trials; i++) if (trial(coap, resource, after, spread)) stale++;
        System.out.println("RESULT " + (after ? "change after registration (control)" : "change during registration")
                + ": observers still on the old value after 10 s " + stale + " of " + trials + ", caught up late " + late + ", observe relations left " + resource.getObserverCount());
        System.exit(0);
    }
}
