package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round starts a fresh container. Of 3 threads released together, one looks up an @ApplicationScoped bean and one
 * a @Singleton bean, each with a 5 ms @PostConstruct, and the third calls Arc.shutdown() 1 ms later. Every bean that
 * was created must also be destroyed (@PreDestroy). Fails on 4.0.1.
 */
class ShutdownDuringCreationProbeTest {
    static final AtomicInteger roles = new AtomicInteger();
    static final LongAdder leakedApp = new LongAdder(), leakedSingleton = new LongAdder(), lookupsRefused = new LongAdder();
    static volatile ArcContainer container;
    static volatile boolean refusedThisRound;
    static volatile String firstRefusal;
    static final AtomicInteger round = new AtomicInteger();
    static final StringBuilder leakRounds = new StringBuilder();

    @BeforeAll
    static void build() throws Exception {
        Boot.start();
        Beans.initNanos = 5_000_000L;
    }

    @BeforeEachInvocation
    void freshContainer() throws Exception {
        Arc.shutdown();
        Boot.start0();
        Beans.reset();
        container = Arc.container();
        roles.set(0);
        refusedThisRound = false;
        round.incrementAndGet();
    }

    @AsyncTest(threads = 3, invocations = 40, timeoutMs = 120_000, useVirtualThreads = false)
    void shutDownWhileABeanIsBeingCreated() throws Exception {
        int role = roles.getAndIncrement();
        try {
            if (role == 0) container.instance(Beans.App.class).get().hello();
            else if (role == 1) container.instance(Beans.Sing.class).get().hello();
            else {
                Thread.sleep(1);
                Arc.shutdown();
            }
        } catch (RuntimeException e) {
            lookupsRefused.increment(); // a lookup that loses to the shutdown may be refused; that is fine
            refusedThisRound = true;
            if (firstRefusal == null) firstRefusal = String.valueOf(e);
        }
    }

    @AfterEachInvocation
    void everyCreatedBeanWasDestroyed() {
        if (Beans.appCreated.get() != Beans.appDestroyed.get() || Beans.singCreated.get() != Beans.singDestroyed.get())
            leakRounds.append(round.get()).append(refusedThisRound ? "r" : "").append(' ');
        if (Beans.appCreated.get() != Beans.appDestroyed.get()) leakedApp.increment();
        if (Beans.singCreated.get() != Beans.singDestroyed.get()) leakedSingleton.increment();
    }

    @AfterAll
    static void verify() {
        Beans.initNanos = 0;
        System.out.println("RESULT rounds=40 created but never destroyed: application-scoped=" + leakedApp + " singleton=" + leakedSingleton + " lookups refused=" + lookupsRefused + " leaking rounds (r = a lookup was refused)=" + leakRounds + " first refusal=" + firstRefusal);
        assertEquals("0 and 0", leakedApp.sum() + " and " + leakedSingleton.sum());
    }
}
