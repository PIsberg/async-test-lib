package com.example.corpus;

// caught-by #1913: DETECTOR SharedCollectionDetector

import org.apache.velocity.Template;
import org.apache.velocity.VelocityContext;
import org.apache.velocity.app.VelocityEngine;
import org.apache.velocity.runtime.resource.loader.StringResourceLoader;
import org.apache.velocity.runtime.resource.util.StringResourceRepository;
import org.apache.velocity.util.DuckType;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.report.Violation;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.StringWriter;
import java.util.List;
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
 * <p>SharedCollectionDetector names it. Each class is cached once per JVM, so a body first clears
 * the cache with Velocity's own {@code DuckType.clearCache()}, under a lock so the clear itself is
 * not a race, waits at a rendezvous until every worker has cleared, and then renders, so the
 * renders write the cache again at once, as the first renders after a start or a clear do. The
 * twin renders under the same lock and draws no such finding.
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
            lock.lock();
            try {
                DuckType.clearCache();
            } finally {
                lock.unlock();
            }
            AsyncTestContext.rendezvous(); // every worker has cleared; the renders start together
            if (locked) {
                lock.lock();
            }
            try {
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

    private static List<Violation> duckTypeFindings(AsyncFindings findings) {
        return findingsNaming(findings, "DuckType").stream()
                .filter(v -> v.detector().equals("SharedCollectionDetector"))
                .toList();
    }

    @Test
    void duckTypeCacheIsReported() throws Throwable {
        AsyncFindings findings = render(false);
        assertFalse(duckTypeFindings(findings).isEmpty(),
                "no SharedCollectionDetector finding names DuckType: " + findings.violations());
    }

    @Test
    void renderingUnderALockDrawsNoDuckTypeFinding() throws Throwable {
        assertEquals(List.of(), findingsNaming(render(true), "DuckType"));
    }
}
