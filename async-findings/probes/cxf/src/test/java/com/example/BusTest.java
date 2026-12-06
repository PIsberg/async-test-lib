package com.example;

import java.util.concurrent.atomic.*;
import org.apache.cxf.Bus;
import org.apache.cxf.BusFactory;
import org.apache.cxf.jaxrs.client.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Many threads create a Bus, call through a client bound to it, and shut it down; counts live threads and failures afterwards. */
class BusTest {
    static Srv srv;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
    static volatile String firstFailure;
    static int threadsBefore;

    @BeforeAll static void start() { srv = new Srv(); threadsBefore = Thread.activeCount(); }

    @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void busPerCall() {
        var id = "bus" + seq.getAndIncrement();
        Bus bus = BusFactory.newInstance().createBus();
        try {
            var api = JAXRSClientFactory.create(srv.url, Srv.Api.class, java.util.List.of(), true);
            WebClient.getConfig(api).getBus();
            var got = api.echo(id);
            if (("ok:" + id).equals(got)) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Throwable t) { failed.incrementAndGet(); if (firstFailure == null) firstFailure = String.valueOf(t); }
        finally { bus.shutdown(true); }
    }

    @AfterAll static void report() throws Exception {
        srv.stop(); Thread.sleep(2000);
        var names = new java.util.TreeMap<String, Integer>();
        Thread.getAllStackTraces().keySet().forEach(t -> names.merge(t.getName().replaceAll("[0-9]+", "N"), 1, Integer::sum));
        System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed + " first=" + firstFailure + " threadsBefore=" + threadsBefore + " after=" + Thread.activeCount() + " " + names);
    }
}
