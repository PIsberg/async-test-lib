package com.example;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.LongAdder;
import org.apache.tika.Tika;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers share one Tika facade and extract text from one HTML document. No assertion; results counted. */
class FacadeTest {
    static final Tika tika = new Tika();
    static final byte[] DOC = "<html><body><p>hello</p></body></html>".getBytes(StandardCharsets.UTF_8);
    static final LongAdder ok = new LongAdder(), wrong = new LongAdder(), failed = new LongAdder();

    @AsyncTest(threads = 8, invocations = 400, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void parse() {
        try {
            if (tika.parseToString(new ByteArrayInputStream(DOC)).trim().equals("hello") && tika.detect(DOC).equals("text/html")) ok.increment(); else wrong.increment();
        } catch (Exception e) { failed.increment(); }
    }

    @AfterAll
    static void report() { System.out.println("RESULT ok=" + ok + " wrong=" + wrong + " exceptions=" + failed); }
}
