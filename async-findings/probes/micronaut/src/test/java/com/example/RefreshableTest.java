package com.example;

import io.micronaut.context.ApplicationContext;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Sixteen workers first-touch one @Refreshable bean through its scoped proxy. */
class RefreshableTest {
    static ApplicationContext ctx; static Beans.Pool pool;

    @BeforeAll static void start() { ctx = ApplicationContext.run(); pool = ctx.getBean(Beans.Pool.class); }

    @AsyncTest(threads = 16, invocations = 1, detectAll = true, timeoutMs = 60_000, useVirtualThreads = false)
    void touch() { pool.ping(); }

    @AfterAll static void report() {
        System.out.println("RESULT RefreshableTest constructed=" + Beans.DUP_NEW + " (1 proxy + targets) postConstruct=" + Beans.DUP_POST + " preDestroy=" + Beans.DUP_PRE + " maxLive=" + Beans.DUP_MAXLIVE);
        ctx.close();
    }
}
