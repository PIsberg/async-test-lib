package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One started CamelContext: direct request/reply, a splitter, a choice and a seda hand-off, all driven from 6 threads. */
class CamelDirectRouteProbeTest {
    CamelContext ctx;
    ProducerTemplate tpl;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final AtomicInteger sedaSeen = new AtomicInteger();
    final AtomicInteger splitSeen = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        ctx = new DefaultCamelContext();
        ctx.addRoutes(new RouteBuilder() {
            @Override public void configure() {
                from("direct:double").process(e -> e.getMessage().setBody(e.getMessage().getBody(Integer.class) * 2));
                from("direct:split").split(body()).process(e -> splitSeen.incrementAndGet()).end()
                        .setBody(constant("done"));
                from("direct:choose").choice()
                        .when(e -> e.getMessage().getBody(Integer.class) % 2 == 0).setBody(constant("even"))
                        .otherwise().setBody(constant("odd")).end();
                from("direct:toSeda").to("seda:sink?waitForTaskToComplete=Never").setBody(constant("queued"));
                from("seda:sink?concurrentConsumers=2").process(e -> sedaSeen.incrementAndGet());
            }
        });
        ctx.start();
        tpl = ctx.createProducerTemplate();
    }

    @AfterEach
    void check() throws Exception {
        int n = bodies.get();
        for (int i = 0; i < 100 && sedaSeen.get() < n; i++) Thread.sleep(50);
        ctx.stop();
        System.out.println("PROBE bodies=" + n + " wrong=" + wrong + " errors=" + errors + " sedaSeen=" + sedaSeen + " splitSeen=" + splitSeen);
        assertEquals(0, errors.get(), "a route call threw");
        assertEquals(0, wrong.get(), "a reply was wrong");
        assertEquals(n, sedaSeen.get(), "seda messages delivered");
        assertEquals(3 * n, splitSeen.get(), "split items processed");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            if (tpl.requestBody("direct:double", n, Integer.class) != n * 2) wrong.incrementAndGet();
            if (!"done".equals(tpl.requestBody("direct:split", List.of(1, 2, 3), String.class))) wrong.incrementAndGet();
            if (!(n % 2 == 0 ? "even" : "odd").equals(tpl.requestBody("direct:choose", n, String.class))) wrong.incrementAndGet();
            if (!"queued".equals(tpl.requestBody("direct:toSeda", n, String.class))) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
