package com.example.corpus;

import org.apache.velocity.Template;
import org.apache.velocity.VelocityContext;
import org.apache.velocity.app.VelocityEngine;
import org.apache.velocity.runtime.resource.loader.StringResourceLoader;
import org.apache.velocity.runtime.resource.util.StringResourceRepository;
import org.apache.velocity.util.DuckType;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.StringWriter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.config;
import static com.example.corpus.LibraryDefectRuns.findingsNaming;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Apache Velocity 2.5 (and 2.4.1): each value of {@code DuckType.Types} keeps a plain
 * {@code HashMap} cache that every rendering thread reads and writes with no lock
 * (async-findings report 78, #1913). Concurrent writes to a {@code HashMap} can lose entries or
 * damage the table; here a lost entry only costs a recomputation, which is why the report rates
 * it low.
 *
 * <p>A detector names it: rendering from several threads draws a finding on the cache. Each class
 * is cached once per JVM, so a body clears the cache with Velocity's own
 * {@code DuckType.clearCache()} before it renders, and every render writes it again, as the first
 * renders after a start or a clear do. The twin does the same under one lock and draws no such
 * finding.
 */
class VelocityLibraryDefectTest {

    public static class BeanA { public String getName() { return "a"; } public int getN() { return 1; } }
    public static class BeanB { public String getName() { return "b"; } public int getN() { return 2; } }
    public static class BeanC { public String getName() { return "c"; } public int getN() { return 3; } }
    public static class BeanD { public String getName() { return "d"; } public int getN() { return 4; } }

    private static Object bean(int i) {
        return switch (i & 3) {
            case 0 -> new BeanA();
            case 1 -> new BeanB();
            case 2 -> new BeanC();
            default -> new BeanD();
        };
    }

    private static AsyncFindings render(boolean locked) throws Throwable {
        String repository = "corpus" + System.nanoTime();
        VelocityEngine engine = new VelocityEngine();
        engine.setProperty("resource.loaders", "string");
        engine.setProperty("resource.loader.string.class", StringResourceLoader.class.getName());
        engine.setProperty("resource.loader.string.repository.name", repository);
        engine.init();
        StringResourceRepository templates = StringResourceLoader.getRepository(repository);
        for (int t = 0; t < 4; t++) {
            templates.putStringResource("t" + t, "#if($b)[" + t + "]$b.name:$b.n#end");
        }
        Lock lock = new ReentrantLock();
        return AsyncTestRunner.run(config(6, 40).build(), () -> {
            int i = ThreadLocalRandom.current().nextInt(1 << 20);
            if (locked) {
                lock.lock();
            }
            try {
                DuckType.clearCache();
                Template template = engine.getTemplate("t" + (i % 4));
                VelocityContext context = new VelocityContext();
                Object b = bean(i);
                context.put("b", b);
                StringWriter out = new StringWriter();
                template.merge(context, out);
                assertFalse(out.toString().isEmpty(), "rendered nothing");
            } finally {
                if (locked) {
                    lock.unlock();
                }
            }
        });
    }

    @Test
    void duckTypeCacheIsReported() throws Throwable {
        AsyncFindings findings = render(false);
        assertFalse(findingsNaming(findings, "DuckType").isEmpty(),
                "no finding names DuckType: " + findings.violations());
    }

    @Test
    void renderingUnderALockDrawsNoDuckTypeFinding() throws Throwable {
        assertEquals(java.util.List.of(), findingsNaming(render(true), "DuckType"));
    }
}
