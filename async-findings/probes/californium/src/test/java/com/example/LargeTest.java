package com.example;

import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import java.util.Arrays;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.server.resources.CoapExchange;

/** Four threads, four clients, one 4000 byte resource. No assertion; empty responses are counted. */
class LargeTest {
    static final Coap coap = new Coap(new CoapResource("big") {
        @Override
        public void handleGET(CoapExchange exchange) {
            byte[] body = new byte[4000];
            Arrays.fill(body, (byte) 'x');
            exchange.respond(new String(body));
        }
    });
    static final LongAdder none = new LongAdder();
    static final LongAdder calls = new LongAdder();

    @AsyncTest(threads = 4, invocations = 50, detectAll = true, timeoutMs = 120_000)
    void getTheSameResource() throws Exception {
        var client = new CoapClient(coap.base + "big").setTimeout(3000L);
        if (client.get() == null) none.increment();
        calls.increment();
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT gets=" + calls + " returned null=" + none);
        coap.server.destroy();
    }
}
