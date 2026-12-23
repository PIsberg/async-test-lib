package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapHandler;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.server.resources.CoapExchange;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Four threads each make an asynchronous GET of one 4,000 byte (block-wise) resource through their own CoapClient on
 * the default endpoint. Every handler should hear onLoad or onError; none should be left waiting.
 */
class ConcurrentLargeGetProbeTest {
    static Coap coap;
    static final LongAdder calls = new LongAdder();
    static final LongAdder loaded = new LongAdder();
    static final LongAdder errors = new LongAdder();
    static final LongAdder neither = new LongAdder();

    @BeforeAll
    static void start() {
        byte[] body = new byte[4000];
        Arrays.fill(body, (byte) 'x');
        coap = new Coap(new CoapResource("big") {
            @Override
            public void handleGET(CoapExchange exchange) {
                exchange.respond(new String(body));
            }
        });
    }

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 300_000, useVirtualThreads = false)
    void asyncGet() throws InterruptedException {
        CountDownLatch heard = new CountDownLatch(1);
        new CoapClient(coap.base + "big").get(new CoapHandler() {
            @Override
            public void onLoad(CoapResponse response) {
                loaded.increment();
                heard.countDown();
            }

            @Override
            public void onError() {
                errors.increment();
                heard.countDown();
            }
        });
        calls.increment();
        if (!heard.await(10, TimeUnit.SECONDS)) {
            neither.increment();
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT async GETs=" + calls.sum() + " onLoad=" + loaded.sum() + " onError=" + errors.sum()
                + " neither within 10 s=" + neither.sum());
        coap.server.destroy();
        assertEquals(0, neither.sum(), "asynchronous GETs whose handler heard nothing");
    }
}
