package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.StringTemplateResolver;
import se.deversity.asynctest.AsyncTest;

/** One shared TemplateEngine with the template cache on, rendering while the cache is cleared: every output must be exact. */
class ThymeleafSharedEngineProbeTest {
    TemplateEngine engine;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        StringTemplateResolver r = new StringTemplateResolver();
        r.setTemplateMode(TemplateMode.HTML);
        r.setCacheable(true);
        engine = new TemplateEngine();
        engine.setTemplateResolver(r);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "render threw");
        assertEquals(0, wrong.get(), "render output differed from the expected one");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            Context ctx = new Context();
            ctx.setVariable("n", n);
            ctx.setVariable("items", java.util.List.of("a", "b", "c"));
            String out = engine.process("<p th:text=\"${n}\">x</p><ul><li th:each=\"i : ${items}\" th:text=\"${i} + ${n}\">i</li></ul>", ctx);
            String want = "<p>" + n + "</p><ul><li>a" + n + "</li><li>b" + n + "</li><li>c" + n + "</li></ul>";
            if (!want.equals(out)) wrong.incrementAndGet();
            String out2 = engine.process("<span th:if=\"${n % 2 == 0}\">even</span><span th:unless=\"${n % 2 == 0}\">odd</span>", ctx);
            if (!(n % 2 == 0 ? "<span>even</span>" : "<span>odd</span>").equals(out2)) wrong.incrementAndGet();
            if (n % 20 == 0) engine.clearTemplateCache();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
