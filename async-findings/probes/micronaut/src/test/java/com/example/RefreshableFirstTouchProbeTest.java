package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.context.scope.refresh.RefreshEvent;
import io.micronaut.runtime.context.scope.refresh.RefreshScope;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round refreshes the scope, so the @Refreshable Beans.Pool has no target, then sixteen threads call it through
 * its proxy at once. Exactly one target should be constructed per round.
 */
class RefreshableFirstTouchProbeTest {
    static ApplicationContext ctx;
    static Beans.Pool pool;
    static RefreshScope scope;
    static int constructedBefore;
    static int postConstructBefore;
    static final LongAdder roundsWithExtra = new LongAdder();
    static final LongAdder extraTargets = new LongAdder();
    static final LongAdder extraPostConstruct = new LongAdder();
    static final LongAdder roundsWithNone = new LongAdder();
    static int worst;

    @BeforeAll
    static void start() {
        ctx = ApplicationContext.run();
        pool = ctx.getBean(Beans.Pool.class);
        scope = ctx.getBean(RefreshScope.class);
    }

    @BeforeEachInvocation
    void refresh() {
        scope.onRefreshEvent(new RefreshEvent()); // synchronous: the current target is disposed of
        constructedBefore = Beans.DUP_NEW.get();
        postConstructBefore = Beans.DUP_POST.get();
    }

    @AsyncTest(threads = 16, invocations = 50, timeoutMs = 300_000, useVirtualThreads = false)
    void firstTouch() {
        pool.ping();
    }

    @AfterEachInvocation
    void targetsBuilt() {
        int built = Beans.DUP_NEW.get() - constructedBefore;
        int opened = Beans.DUP_POST.get() - postConstructBefore;
        if (built == 0) roundsWithNone.increment();
        if (built > 1) {
            roundsWithExtra.increment();
            extraTargets.add(built - 1);
        }
        if (opened > 1) extraPostConstruct.add(opened - 1);
        worst = Math.max(worst, built);
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds with more than one target=" + roundsWithExtra.sum() + " of 50, extra targets="
                + extraTargets.sum() + " extra @PostConstruct=" + extraPostConstruct.sum() + " most in one round=" + worst
                + " rounds with none=" + roundsWithNone.sum());
        ctx.close();
        assertEquals("0 extra, 0 rounds with none", extraTargets.sum() + " extra, " + roundsWithNone.sum() + " rounds with none");
    }
}
