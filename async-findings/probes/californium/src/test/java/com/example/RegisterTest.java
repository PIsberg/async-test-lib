package com.example;

import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** One observer registers per invocation while the resource changes once. No assertion; stale observers are counted. */
class RegisterTest {
    static final Register.Value resource = new Register.Value("value");
    static final Coap coap = new Coap(resource);
    static final LongAdder stale = new LongAdder();
    static final LongAdder trials = new LongAdder();

    @AsyncTest(threads = 1, invocations = 1000, detectAll = true, timeoutMs = 200_000)
    void observeWhileChanging() throws Exception {
        if (Register.trial(coap, resource, false, 2000)) stale.increment();
        trials.increment();
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT trials=" + trials + " observers still on the old value after 10 s=" + stale);
        coap.server.destroy();
    }
}
