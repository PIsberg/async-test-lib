package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/**
 * In every round an observer registers while another thread changes the observed resource once. Afterwards the
 * observer must have the new value; an observer still on the old one after 10 s is stale for good. Fails on 3.14.0.
 */
class RegisterProbeTest {
    static final Register.Value resource = new Register.Value("value");
    static final Coap coap = new Coap(resource);
    static final LongAdder stale = new LongAdder(), trials = new LongAdder();

    @AsyncTest(threads = 1, invocations = 500, timeoutMs = 600_000)
    void observeWhileChanging() throws Exception {
        if (Register.trial(coap, resource, false, 2000)) stale.increment();
        trials.increment();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT trials=" + trials + " observers still on the old value after 10 s=" + stale);
        coap.server.destroy();
        assertEquals(0, stale.sum(), "observers left on the old value");
    }
}
