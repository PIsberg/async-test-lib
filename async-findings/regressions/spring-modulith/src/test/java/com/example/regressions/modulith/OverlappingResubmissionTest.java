package com.example.regressions.modulith;

import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.regressions.modulith.Runs.causeChain;
import static com.example.regressions.modulith.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Modulith 2.2.0 (spring-modulith-starter-jdbc, with spring-boot-starter-jdbc 4.2.0): when
 * two instances resubmit failed event publications at once, a listener runs twice for the same
 * publication (async-findings report 62, #1902; upstream spring-modulith#1971, fix #1972 open).
 * {@code DefaultEventPublicationRegistry.processPublications} claims each row with
 * {@code markResubmitted}, whose condition is {@code COMPLETION_DATE IS NULL AND (STATUS IS NULL OR
 * STATUS != 'RESUBMITTED')}; once the first claimant's listener has moved the row to
 * {@code PROCESSING}, the second claim matches again. The report's probe saw 10 to 45 of 400 events
 * handled twice in each of 10 runs, and its plain program 27 to 32 of 50 on H2 when the second
 * instance fell behind by 5 ms per publication.
 *
 * <p>Two application contexts share one embedded H2 database. Each round the first worker
 * publishes 20 events whose listener fails once; then both workers call
 * {@code FailedEventPublications.resubmit}, one per instance, the second with a filter that spends
 * 5 ms per publication, the report's way of putting it behind the first between reading the list
 * and claiming a row (two calls in lockstep did not collide in the report). The invariant: every
 * publication is handled successfully exactly once. The twin makes the same two calls one at a
 * time, under one lock, as a scheduler lock across instances would.
 */
class OverlappingResubmissionTest {

    private static final int ROUNDS = 10;
    private static final int EVENTS = 20;
    private static final AtomicLong ORDERS = new AtomicLong();

    private static void run(boolean oneAtATime) throws Throwable {
        String database = "modulith" + oneAtATime;
        ConfigurableApplicationContext first = Shop.start(database);
        ConfigurableApplicationContext second = Shop.start(database);
        try {
            Object schedulerLock = new Object();
            long base = ORDERS.getAndAdd(ROUNDS * EVENTS);
            AtomicInteger bodies = new AtomicInteger();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                boolean firstInstance = body % 2 == 0;
                long from = base + (long) index * EVENTS;
                if (firstInstance) {
                    for (long order = from; order < from + EVENTS; order++) {
                        Shop.publish(first, order);
                    }
                    Shop.await(first, "FAILED", EVENTS);
                }
                AsyncTestContext.rendezvous(); // 20 publications have failed once
                ConfigurableApplicationContext app = firstInstance ? first : second;
                ResubmissionOptions options = firstInstance ? ResubmissionOptions.defaults()
                        : ResubmissionOptions.defaults().withFilter(publication -> {
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return true;
                        });
                FailedEventPublications failed = app.getBean(FailedEventPublications.class);
                if (oneAtATime) {
                    synchronized (schedulerLock) {
                        failed.resubmit(options);
                    }
                } else {
                    failed.resubmit(options);
                }
                AsyncTestContext.rendezvous(); // both resubmissions have returned
                if (firstInstance) {
                    Shop.await(first, "COMPLETED", (index + 1) * EVENTS);
                    Shop.awaitIdle(first);
                    Shop.awaitIdle(second);
                    int twice = 0;
                    int never = 0;
                    for (long order = from; order < from + EVENTS; order++) {
                        AtomicInteger handled = Shop.HANDLED.get(order);
                        if (handled == null) {
                            never++;
                        } else if (handled.get() > 1) {
                            twice++;
                        }
                    }
                    if (twice > 0) {
                        throw new AssertionError(twice + " of " + EVENTS
                                + " failed publications were handled successfully more than once in round " + index);
                    }
                    if (never > 0) {
                        throw new AssertionError(never + " of " + EVENTS + " failed publications were never handled in round "
                                + index + ", registry " + Shop.statuses(first));
                    }
                }
            });
        } finally {
            second.close();
            first.close();
        }
    }

    @Test
    void overlappingResubmissionsHandleAPublicationTwice() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("failed publications were handled successfully more than once"), chain);
    }

    @Test
    void resubmissionsOneAtATimeHandleEveryPublicationOnce() throws Throwable {
        run(true);
    }
}
