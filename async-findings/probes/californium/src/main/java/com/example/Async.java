package com.example;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapHandler;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.server.resources.CoapExchange;

/** Four asynchronous GETs of one 4000 byte resource. Which handlers hear anything within ten seconds? */
public final class Async {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run());
        System.exit(0);
    }

    public static String run() throws Exception {
        var body = new byte[4000];
        Arrays.fill(body, (byte) 'x');
        var resource = new CoapResource("big") {
            @Override
            public void handleGET(CoapExchange exchange) {
                exchange.respond(new String(body));
            }
        };
        var coap = new Coap(resource);
        var loaded = new AtomicInteger();
        var errors = new AtomicInteger();
        for (int i = 0; i < 4; i++) {
            new CoapClient(coap.base + "big").get(new CoapHandler() {
                @Override
                public void onLoad(CoapResponse response) {
                    loaded.incrementAndGet();
                }

                @Override
                public void onError() {
                    errors.incrementAndGet();
                }
            });
        }
        Thread.sleep(10_000);
        coap.server.destroy();
        return "four async GETs, ten seconds later: onLoad=" + loaded + " onError=" + errors + " neither=" + (4 - loaded.get() - errors.get());
    }
}
