package com.example;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import jakarta.enterprise.event.Event;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers use one container: lazy beans, request context per body, events, Instance handles. */
class ArcAsyncTest {
    static final AtomicInteger bodies = new AtomicInteger(), bad = new AtomicInteger();

    @BeforeAll static void start() throws Exception { Boot.start(); }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void useContainer() {
        var c = Arc.container(); bodies.incrementAndGet();
        if (c.instance(Beans.App.class).get().hello() != 1) bad.incrementAndGet();
        if (c.instance(Beans.Sing.class).get().hello() != 1) bad.incrementAndGet();
        ManagedContext rc = c.requestContext(); rc.activate();
        try {
            var q = c.instance(Beans.Req.class).get(); String me = Thread.currentThread().getName(); q.set(me);
            if (!me.equals(q.value())) bad.incrementAndGet();
        } finally { rc.terminate(); }
        var h = c.instance(Beans.Dep.class); h.get(); h.destroy();
        c.beanManager().getEvent().select(String.class).fire("e");
    }

    @AfterAll static void report() {
        System.out.println("RESULT bodies=" + bodies + " bad=" + bad + " appCreated=" + Beans.appCreated + " singCreated=" + Beans.singCreated
            + " req " + Beans.reqCreated + "/" + Beans.reqDestroyed + " dep " + Beans.depCreated + "/" + Beans.depDestroyed + " observed=" + Beans.observed);
        Arc.shutdown();
        System.out.println("RESULT afterShutdown app " + Beans.appCreated + "/" + Beans.appDestroyed + " sing " + Beans.singCreated + "/" + Beans.singDestroyed);
    }
}
