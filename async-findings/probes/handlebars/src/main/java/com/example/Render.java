package com.example;

import com.github.jknack.handlebars.Handlebars;
import com.github.jknack.handlebars.Helper;
import com.github.jknack.handlebars.Options;
import com.github.jknack.handlebars.Template;
import com.github.jknack.handlebars.cache.ConcurrentMapTemplateCache;
import com.github.jknack.handlebars.cache.HighConcurrencyTemplateCache;
import com.github.jknack.handlebars.io.StringTemplateSource;
import com.github.jknack.handlebars.io.TemplateLoader;
import com.github.jknack.handlebars.io.TemplateSource;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** -Dcache=high|map|none. Threads compile+render templates (with partials and a helper) from a mutable in-memory loader; output must match the expected text. */
public final class Render {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 3000), names = Integer.getInteger("names", 30);
        var cache = System.getProperty("cache", "high");
        var versions = new ConcurrentHashMap<String, Integer>();
        var counter = new AtomicInteger();
        TemplateLoader loader = new TemplateLoader() {
            public TemplateSource sourceAt(String location) throws IOException {
                int v = versions.getOrDefault(location, 0);
                return new StringTemplateSource(location, location.equals("p") ? "P" : "T" + location + "-v" + v + ":{{name}}:{{> p}}:{{up name}}") {
                    @Override public long lastModified() { return versions.getOrDefault(location, 0); }
                };
            }
            public String resolve(String uri) { return uri; }
            public String getPrefix() { return ""; }
            public String getSuffix() { return ""; }
            public void setPrefix(String p) { }
            public void setSuffix(String s) { }
            public void setCharset(Charset c) { }
            public Charset getCharset() { return java.nio.charset.StandardCharsets.UTF_8; }
        };
        var hb = new Handlebars(loader);
        if (cache.equals("high")) hb.with(new HighConcurrencyTemplateCache().setReload(Boolean.getBoolean("reload")));
        else if (cache.equals("map")) hb.with(new ConcurrentMapTemplateCache().setReload(Boolean.getBoolean("reload")));
        else hb.with(com.github.jknack.handlebars.cache.NullTemplateCache.INSTANCE);
        hb.registerHelper("up", (Helper<Object>) (ctx, opt) -> String.valueOf(ctx).toUpperCase());
        var bad = new LongAdder(); var ok = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        var stop = new AtomicBoolean();
        if (Boolean.getBoolean("reload")) pool.execute(() -> { while (!stop.get()) { versions.merge("t" + ThreadLocalRandom.current().nextInt(names), 1, Integer::sum); try { Thread.sleep(1); } catch (InterruptedException e) { return; } } });
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        String n = "t" + ((id * 7 + i) % names);
                        Template tpl = hb.compile(n);
                        String out = tpl.apply(Map.of("name", "x" + id));
                        if (out.startsWith("T" + n + "-v") && out.contains(":x" + id + ":") && out.endsWith(":P:X" + id)) ok.increment(); else bad.increment();
                    }
                } catch (Throwable e) {
                    var m = String.valueOf(e.getMessage()).split("\n")[0];
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (m.length() > 100 ? m.substring(0, 100) : m), k -> new LongAdder()).increment();
                } finally { done.countDown(); }
            });
        }
        done.await(120, TimeUnit.SECONDS); stop.set(true);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT cache=" + cache + " reload=" + Boolean.getBoolean("reload") + " " + threads + " threads x " + per + ": ok " + ok + ", wrong " + bad + ", exceptions " + err);
        System.exit(0);
    }
}
