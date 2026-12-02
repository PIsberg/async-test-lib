package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.time.FastDateFormat;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/** FastDateFormat is documented thread-safe: format and parse of one instant from 6 threads, plus the shared instance cache. */
class Lang3FastDateProbeTest {
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "format or parse threw");
        assertEquals(0, wrong.get(), "a formatted or parsed value was wrong");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            String[] patterns = {"yyyy-MM-dd HH:mm:ss.SSS", "EEE, d MMM yyyy HH:mm:ss Z", "yy/M/d h:mm a", "yyyy-DDD'T'HH"};
            String p = patterns[n % patterns.length];
            TimeZone tz = TimeZone.getTimeZone(n % 2 == 0 ? "UTC" : "Europe/Stockholm");
            FastDateFormat f = FastDateFormat.getInstance(p, tz, Locale.US);
            Date d = new Date(1_700_000_000_000L + (n % 50) * 3_600_000L);
            String s = f.format(d);
            Date back = f.parse(s);
            if (!f.format(back).equals(s)) wrong.incrementAndGet();
            if (FastDateFormat.getInstance(p, tz, Locale.US) != f) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
