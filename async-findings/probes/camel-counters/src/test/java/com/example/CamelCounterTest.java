package com.example;

import java.util.ArrayList;
import java.util.List;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.processor.ChoiceProcessor;
import org.apache.camel.processor.FilterProcessor;
import org.junit.jupiter.api.Test;

/** Plain threads, no agent: do Camel's filter and choice counters lose increments? */
class CamelCounterTest {

    @Test
    void count() throws Exception {
        CamelContext ctx = new DefaultCamelContext();
        ctx.addRoutes(new RouteBuilder() {
            @Override public void configure() {
                from("direct:f").filter(constant(true)).id("f").setBody(constant("in")).end();
                from("direct:c").choice().id("c").when(constant(false)).setBody(constant("no"))
                        .otherwise().setBody(constant("o")).end();
            }
        });
        ctx.start();
        int threads = 8;
        int each = 50_000;
        for (int run = 1; run <= 3; run++) {
            FilterProcessor f = ctx.getProcessor("f", FilterProcessor.class);
            ChoiceProcessor c = ctx.getProcessor("c", ChoiceProcessor.class);
            f.reset();
            c.reset();
            List<Thread> ts = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                Thread th = new Thread(() -> {
                    ProducerTemplate tpl = ctx.createProducerTemplate();
                    for (int i = 0; i < each; i++) {
                        tpl.sendBody("direct:f", i);
                        tpl.sendBody("direct:c", i);
                    }
                });
                ts.add(th);
                th.start();
            }
            for (Thread th : ts) {
                th.join();
            }
            long expected = (long) threads * each;
            System.out.println("COUNT run=" + run + " expected=" + expected + " filtered=" + f.getFilteredCount()
                    + " notFiltered=" + c.getNotFilteredCount());
        }
        ctx.stop();
    }
}
