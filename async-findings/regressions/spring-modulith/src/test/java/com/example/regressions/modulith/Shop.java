package com.example.regressions.modulith;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import se.deversity.asynctest.RunOutcomes;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An application with one persistent event listener, started twice against one embedded H2
 * database to stand in for two instances. The listener fails the first attempt at each order and
 * handles every later one, taking 50 ms, as the report's probe did.
 */
@SpringBootApplication
@EnableAsync
public class Shop {

    /** The event every publication carries. */
    public record OrderPaid(long order) { }

    /** Attempts per order, across both instances in this JVM. */
    static final Map<Long, AtomicInteger> ATTEMPTS = new ConcurrentHashMap<>();

    /**
     * Successful handlings, as runs in the outcomes of the test run in progress; each run installs
     * its own, so the twin starts clean.
     */
    static final AtomicReference<RunOutcomes> OUTCOMES = new AtomicReference<>(new RunOutcomes());

    /** The persistent listener, run asynchronously in a transaction of its own. */
    public static class Shipping {
        @ApplicationModuleListener
        public void on(OrderPaid event) throws InterruptedException {
            if (ATTEMPTS.computeIfAbsent(event.order(), k -> new AtomicInteger()).incrementAndGet() == 1) {
                throw new IllegalStateException("warehouse down");
            }
            Thread.sleep(50);
            OUTCOMES.get().recordRun(event.order());
        }
    }

    @Bean
    Shipping shipping() {
        return new Shipping();
    }

    static ConfigurableApplicationContext start(String database) {
        System.setProperty("org.springframework.boot.logging.LoggingSystem", "none");
        return new SpringApplicationBuilder(Shop.class).web(WebApplicationType.NONE).run(
                "--spring.datasource.url=jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.modulith.events.jdbc.schema-initialization.enabled=true",
                "--spring.task.execution.pool.core-size=8", "--logging.level.root=OFF", "--spring.main.banner-mode=off");
    }

    static void publish(ConfigurableApplicationContext app, long order) {
        new TransactionTemplate(app.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(tx -> ((ApplicationEventPublisher) app).publishEvent(new OrderPaid(order)));
    }

    static int count(ConfigurableApplicationContext app, String status) {
        return app.getBean(JdbcTemplate.class)
                .queryForObject("SELECT COUNT(*) FROM event_publication WHERE status = ?", Integer.class, status);
    }

    static String statuses(ConfigurableApplicationContext app) {
        return app.getBean(JdbcTemplate.class)
                .queryForList("SELECT status AS s, COUNT(*) AS n FROM event_publication GROUP BY status ORDER BY status")
                .stream().map(r -> r.get("s") + "=" + r.get("n")).toList().toString();
    }

    /** Waits until the registry holds {@code expected} publications in {@code status}. */
    static void await(ConfigurableApplicationContext app, String status, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (count(app, status) != expected) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("waited 60 s for " + status + "=" + expected + ", have " + statuses(app));
            }
            Thread.sleep(10);
        }
    }

    /** Waits until no listener invocation runs or waits in the instance's task executor. */
    static void awaitIdle(ConfigurableApplicationContext app) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        for (ThreadPoolTaskExecutor executor : app.getBeansOfType(ThreadPoolTaskExecutor.class).values()) {
            while (executor.getActiveCount() > 0 || !executor.getThreadPoolExecutor().getQueue().isEmpty()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("the listener executor was still busy after 60 s");
                }
                Thread.sleep(10);
            }
        }
    }
}
