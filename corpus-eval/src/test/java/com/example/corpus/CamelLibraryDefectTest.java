package com.example.corpus;

// caught-by #1914: DETECTOR AtomicityValidator

import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.processor.ChoiceProcessor;
import org.apache.camel.processor.FilterProcessor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.config;
import static com.example.corpus.LibraryDefectRuns.findingsNaming;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Apache Camel 4.24.0 (and 4.23.0): {@code FilterProcessor.filtered} and
 * {@code ChoiceProcessor.notFiltered} are plain {@code long} counters that every routing thread
 * increments with {@code ++}, so the route statistics lose counts; plain threads lost 2.3 to 6.7
 * percent (async-findings report 78, #1914). Routing itself is unaffected.
 *
 * <p>AtomicityValidator names both fields (at PROMPT tier). The twin routes the same messages one at a time under a lock:
 * no finding on either field, and every count arrives.
 */
class CamelLibraryDefectTest {

    private static final int SENDS = 20;

    private record Routed(AsyncFindings findings, long filtered, long notFiltered, long sent) { }

    private static Routed route(boolean locked) throws Throwable {
        CamelContext context = new DefaultCamelContext();
        context.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:filter").filter(constant(true)).id("filter").setBody(constant("in")).end();
                from("direct:choice").choice().id("choice").when(constant(false)).setBody(constant("no"))
                        .otherwise().setBody(constant("otherwise")).end();
            }
        });
        context.start();
        try {
            ProducerTemplate producer = context.createProducerTemplate();
            Lock lock = new ReentrantLock();
            int threads = 6;
            int invocations = 30;
            AsyncFindings findings = LibraryDefectRuns.run(config(threads, invocations).build(), () -> {
                for (int i = 0; i < SENDS; i++) {
                    if (locked) {
                        lock.lock();
                    }
                    try {
                        producer.sendBody("direct:filter", i);
                        producer.sendBody("direct:choice", i);
                    } finally {
                        if (locked) {
                            lock.unlock();
                        }
                    }
                }
            });
            return new Routed(findings, context.getProcessor("filter", FilterProcessor.class).getFilteredCount(),
                    context.getProcessor("choice", ChoiceProcessor.class).getNotFilteredCount(),
                    (long) threads * invocations * SENDS);
        } finally {
            context.stop();
        }
    }

    private static java.util.List<se.deversity.asynctest.report.Violation> atomicityFindingsNaming(
            AsyncFindings findings, String field) {
        return findingsNaming(findings, field).stream().filter(v -> v.detector().equals("AtomicityValidator")).toList();
    }

    @Test
    @Tag("async-finding-1914")
    void routeCountersAreReported() throws Throwable {
        AsyncFindings findings = route(false).findings();
        assertFalse(atomicityFindingsNaming(findings, "FilterProcessor.filtered").isEmpty(),
                "no AtomicityValidator finding names FilterProcessor.filtered: " + findings.violations());
        assertFalse(atomicityFindingsNaming(findings, "ChoiceProcessor.notFiltered").isEmpty(),
                "no AtomicityValidator finding names ChoiceProcessor.notFiltered: " + findings.violations());
    }

    @Test
    void routingUnderALockCountsEveryMessage() throws Throwable {
        Routed routed = route(true);
        assertEquals(java.util.List.of(), findingsNaming(routed.findings(), "FilterProcessor.filtered"));
        assertEquals(java.util.List.of(), findingsNaming(routed.findings(), "ChoiceProcessor.notFiltered"));
        assertEquals(routed.sent(), routed.filtered());
        assertEquals(routed.sent(), routed.notFiltered());
    }
}
