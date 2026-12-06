package com.example;

import feign.AsyncFeign;
import feign.Feign;
import feign.Request;
import feign.Retryer;
import feign.http2client.Http2Client;
import feign.querymap.BeanQueryMapEncoder;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Workers share one Feign proxy per client kind against an embedded JDK HttpServer that echoes path, query, header and body. */
class FeignTest {
    static Srv srv; static Api plain, h11, beans; static AsyncApi async;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        srv = new Srv();
        Request.Options o = new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true);
        Retryer r = new Retryer.Default(2, 10, 4);
        plain = Feign.builder().options(o).retryer(r).errorDecoder(Stress.RETRY_503).requestInterceptor(t -> t.header("X-Extra", "e")).target(Api.class, srv.url());
        h11 = Feign.builder().client(new Http2Client()).options(o).retryer(r).errorDecoder(Stress.RETRY_503).target(Api.class, srv.url());
        beans = Feign.builder().options(o).queryMapEncoder(new BeanQueryMapEncoder()).target(Api.class, srv.url());
        async = AsyncFeign.<Object>builder().client(new Http2Client()).options(o).retryer(r).errorDecoder(Stress.RETRY_503).target(AsyncApi.class, srv.url());
    }

    private static void check(String got, String want) { if (want.equals(got)) ok.incrementAndGet(); else wrong.incrementAndGet(); }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void sync() {
        String id = "s" + seq.getAndIncrement();
        try {
            check(plain.get(id, "v" + id), "/echo/" + id + "|q=v" + id + "|" + id + "|");
            check(plain.post(id, "b" + id), "/echo/" + id + "|null|" + id + "|b" + id);
            check(plain.flaky(id), "/flaky/" + id + "|null|" + id + "|");
            check(h11.get(id, "v" + id), "/echo/" + id + "|q=v" + id + "|" + id + "|");
            check(beans.bean(id, new Stress.Bean("x", 1)).startsWith("/echo/" + id + "|") ? "k" : "n", "k");
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void asyncCalls() {
        String id = "a" + seq.getAndIncrement();
        try {
            check(async.get(id, "v" + id).get(20, TimeUnit.SECONDS), "/echo/" + id + "|q=v" + id + "|" + id + "|");
            check(async.flaky(id).get(20, TimeUnit.SECONDS), "/flaky/" + id + "|null|" + id + "|");
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() { srv.close(); System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed); }
}
