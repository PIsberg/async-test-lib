package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.format.DateTimeFormat;
import org.joda.time.format.DateTimeFormatter;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: DateTimeFormat.forPattern (a shared cache) and DateTimeZone.forID return formatters and
 * zones that print and parse correctly from every thread.
 */
class JodaFormatterCacheProbeTest {
    private static final String[] ZONES = {"Europe/Stockholm", "America/New_York", "Asia/Tokyo", "Australia/Sydney", "UTC", "Africa/Cairo"};
    private final AtomicInteger wrong = new AtomicInteger();

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        assertEquals(0, wrong.get(), "wrong print/parse results");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void formatsAndParses() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        // a fresh pattern most of the time, so the cache keeps inserting
        String pattern = "yyyy-MM-dd'T'HH:mm:ss.SSS '" + r.nextInt(5000) + "'";
        DateTimeZone zone = DateTimeZone.forID(ZONES[r.nextInt(ZONES.length)]);
        DateTimeFormatter f = DateTimeFormat.forPattern(pattern).withZone(zone);
        DateTime t = new DateTime(r.nextLong(0, 4_000_000_000_000L), zone);
        String s = f.print(t);
        if (f.parseMillis(s) != t.getMillis()) {
            wrong.incrementAndGet();
        }
    }
}
