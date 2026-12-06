package com.example;

import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.server.resources.CoapExchange;

/**
 * Several threads, each with its own CoapClient, GET the same resource. {@code -Dsize=4000} needs block-wise transfer,
 * {@code -Dsize=100} does not (control).
 */
public final class Large {
    public static void main(String[] args) throws Exception {
        int size = Integer.getInteger("size", 4000);
        int threads = Integer.getInteger("threads", 4);
        int gets = Integer.getInteger("gets", 50);
        boolean separate = Boolean.getBoolean("separate");
        boolean distinct = Boolean.getBoolean("distinct");
        var body = new byte[size];
        Arrays.fill(body, (byte) 'x');
        var resource = new CoapResource("big") {
            @Override
            public void handleGET(CoapExchange exchange) {
                exchange.respond(new String(body));
            }
        };
        var coap = new Coap(resource);
        if (distinct) {
            for (int t = 0; t < threads; t++) {
                coap.server.add(new CoapResource("big" + t) {
                    @Override
                    public void handleGET(CoapExchange exchange) {
                        exchange.respond(new String(body));
                    }
                });
            }
        }
        var ok = new LongAdder();
        var none = new LongAdder();
        var failed = new LongAdder();
        var wrong = new LongAdder();
        var workers = new Thread[threads];
        long start = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            String path = distinct ? "big" + t : "big";
            workers[t] = new Thread(() -> {
                var client = new CoapClient(coap.base + path).setTimeout(3000L);
                if (separate) client.setEndpoint(Coap.clientEndpoint());
                for (int i = 0; i < gets; i++) {
                    try {
                        CoapResponse r = client.get();
                        if (r == null) none.increment();
                        else if (r.getPayload().length != size) wrong.increment();
                        else ok.increment();
                    } catch (Exception e) {
                        failed.increment();
                    }
                }
            });
            workers[t].start();
        }
        for (var w : workers) w.join();
        System.out.println("RESULT size=" + size + " threads=" + threads + (separate ? " own endpoint each" : "") + (distinct ? " distinct resources" : "") + ": complete=" + ok + " null=" + none + " wrongLength=" + wrong
                + " exception=" + failed + " of " + threads * gets + " in " + (System.nanoTime() - start) / 1_000_000 + " ms");
        System.exit(0);
    }
}
