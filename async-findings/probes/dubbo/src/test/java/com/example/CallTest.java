package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers call one shared Dubbo proxy over a direct url; every reply and attachment must be the caller's own. */
class CallTest {
    static Env env = new Env(); static Svc svc;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll static void start() { svc = env.start(); }

    @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void call() {
        try {
            String k = "c" + seq.getAndIncrement();
            boolean good = ("ok:" + k).equals(svc.echo(k));
            RpcContext.getClientAttachment().setAttachment("k", k);
            good &= k.equals(svc.att("k"))
                && ("async:" + k).equals(svc.asyncEcho(k).get());
            if (good) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll static void report() { env.stop(); System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed); }
}
