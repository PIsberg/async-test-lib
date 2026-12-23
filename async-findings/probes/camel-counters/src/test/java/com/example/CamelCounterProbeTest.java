package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.processor.ChoiceProcessor;
import org.apache.camel.processor.FilterProcessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Every message sent to direct:f matches its filter, and every message sent to direct:c takes the otherwise branch of
 * its choice. 8 threads route 200 messages each per round, 100 rounds. The filter's filtered count and the choice's
 * not-filtered count must equal the number of messages sent.
 */
class CamelCounterProbeTest {
    static CamelContext ctx;
    static ProducerTemplate template;
    static final AtomicLong sent = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        ctx = new DefaultCamelContext();
        ctx.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:f").filter(constant(true)).id("f").setBody(constant("in")).end();
                from("direct:c").choice().id("c").when(constant(false)).setBody(constant("no"))
                        .otherwise().setBody(constant("o")).end();
            }
        });
        ctx.start();
        template = ctx.createProducerTemplate();
    }

    @AsyncTest(threads = 8, invocations = 100, timeoutMs = 300_000)
    void route() {
        for (int i = 0; i < 200; i++) {
            template.sendBody("direct:f", i);
            template.sendBody("direct:c", i);
            sent.incrementAndGet();
        }
    }

    @AfterAll
    static void countersMatch() {
        long filtered = ctx.getProcessor("f", FilterProcessor.class).getFilteredCount();
        long otherwise = ctx.getProcessor("c", ChoiceProcessor.class).getNotFilteredCount();
        System.out.println("RESULT sent=" + sent + " filtered=" + filtered + " notFiltered=" + otherwise);
        ctx.stop();
        assertEquals(sent.get(), filtered, "FilterProcessor.getFilteredCount()");
        assertEquals(sent.get(), otherwise, "ChoiceProcessor.getNotFilteredCount()");
    }
}
