package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Parse and a shared Cleaner/Safelist from 6 threads: every output must equal what a single thread produces. */
class JsoupSharedProbeTest {
    Safelist safelist;
    Cleaner cleaner;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        safelist = Safelist.basic().addTags("section").addAttributes("a", "data-x");
        cleaner = new Cleaner(safelist);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "parse or clean threw");
        assertEquals(0, wrong.get(), "output differed from the expected one");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            String html = "<section><p>n" + n + "<script>x()</script><a href=\"http://e.x/\" onclick=\"y()\" data-x=\"" + n + "\">l</a></p></section>";
            Document dirty = Jsoup.parseBodyFragment(html);
            Document clean = cleaner.clean(dirty);
            String want = "<section>\n <p>n" + n + "<a href=\"http://e.x/\" data-x=\"" + n + "\" rel=\"nofollow\">l</a></p>\n</section>";
            if (!want.equals(clean.body().html())) wrong.incrementAndGet();
            if (!Jsoup.parse("<div><b>" + n + "</b></div>").select("b").text().equals(String.valueOf(n))) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
