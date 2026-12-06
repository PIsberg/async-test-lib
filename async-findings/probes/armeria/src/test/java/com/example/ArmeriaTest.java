package com.example;

import com.linecorp.armeria.client.*;
import com.linecorp.armeria.client.circuitbreaker.*;
import com.linecorp.armeria.client.retry.*;
import com.linecorp.armeria.common.*;
import com.linecorp.armeria.server.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers share one WebClient (retry and circuit breaker decorators) against Armeria's embedded server; each checks that its reply carries its own id. */
class ArmeriaTest {
    static Server sv; static WebClient client, plain;
    static final AtomicInteger seq = new AtomicInteger();
    static final ConcurrentHashMap<String, AtomicInteger> seen = new ConcurrentHashMap<>();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() {
        sv = Server.builder().http(0)
            .service("/echo/{id}", (ctx, req) -> HttpResponse.of("id=" + ctx.pathParam("id")))
            .service("/r/{id}", (ctx, req) -> seen.computeIfAbsent(ctx.pathParam("id"), k -> new AtomicInteger()).incrementAndGet() == 1 ? HttpResponse.of(503) : HttpResponse.of("id=" + ctx.pathParam("id")))
            .build();
        sv.start().join();
        String base = "http://127.0.0.1:" + sv.activeLocalPort();
        plain = WebClient.of(base);
        client = WebClient.builder(base)
            .decorator(RetryingClient.builder(RetryRule.onServerErrorStatus()).maxTotalAttempts(3).newDecorator())
            .decorator(CircuitBreakerClient.newDecorator(CircuitBreaker.ofDefaultName(), CircuitBreakerRule.onServerErrorStatus()))
            .build();
    }

    @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void sharedClient() {
        try {
            String id = "w" + seq.getAndIncrement();
            String a = plain.get("/echo/" + id).aggregate().get(20, TimeUnit.SECONDS).contentUtf8();
            String b = client.get("/r/" + id).aggregate().get(20, TimeUnit.SECONDS).contentUtf8();
            if (a.equals("id=" + id) && b.equals("id=" + id)) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() { sv.stop().join(); System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed); }
}
