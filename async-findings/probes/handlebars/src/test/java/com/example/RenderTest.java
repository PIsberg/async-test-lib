package com.example;

import com.github.jknack.handlebars.Handlebars;
import com.github.jknack.handlebars.Helper;
import com.github.jknack.handlebars.cache.HighConcurrencyTemplateCache;
import com.github.jknack.handlebars.io.StringTemplateSource;
import com.github.jknack.handlebars.io.TemplateLoader;
import com.github.jknack.handlebars.io.TemplateSource;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers compile and render from one shared Handlebars with a HighConcurrencyTemplateCache. No assertion; wrong output counted. */
class RenderTest {
    static final Handlebars hb;
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    static {
        TemplateLoader loader = new TemplateLoader() {
            public TemplateSource sourceAt(String l) { return new StringTemplateSource(l, l.equals("p") ? "P" : "T" + l + ":{{name}}:{{> p}}:{{up name}}"); }
            public String resolve(String u) { return u; }
            public String getPrefix() { return ""; }
            public String getSuffix() { return ""; }
            public void setPrefix(String p) { }
            public void setSuffix(String s) { }
            public void setCharset(Charset c) { }
            public Charset getCharset() { return java.nio.charset.StandardCharsets.UTF_8; }
        };
        hb = new Handlebars(loader).with(new HighConcurrencyTemplateCache());
        hb.registerHelper("up", (Helper<Object>) (c, o) -> String.valueOf(c).toUpperCase());
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void render() {
        try {
            long n = ok.get() % 30;
            String out = hb.compile("t" + n).apply(Map.of("name", "x"));
            if (out.endsWith(":x:P:X")) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() { System.out.println("RESULT ok=" + ok + " wrong=" + wrong + " exceptions=" + failed); }
}
