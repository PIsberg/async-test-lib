package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** An application with one persistent event listener, startable several times against one database. */
@SpringBootApplication
@EnableAsync
public class Shop {

    public record OrderPaid(long order) {}

    /** What the listener did, across every application context in this JVM. */
    public static final Map<Long, AtomicInteger> shipped = new ConcurrentHashMap<>();
    public static final Map<Long, AtomicInteger> running = new ConcurrentHashMap<>();
    public static final AtomicInteger overlapping = new AtomicInteger();
    public static volatile Behaviour behaviour = order -> Thread.sleep(50);

    public interface Behaviour {
        void handle(long order) throws Exception;
    }

    public static class Shipping {
        @ApplicationModuleListener
        public void on(OrderPaid event) throws Exception {
            if (running.computeIfAbsent(event.order(), k -> new AtomicInteger()).incrementAndGet() > 1) overlapping.incrementAndGet();
            try {
                behaviour.handle(event.order());
                shipped.computeIfAbsent(event.order(), k -> new AtomicInteger()).incrementAndGet();
            } finally {
                running.get(event.order()).decrementAndGet();
            }
        }
    }

    @Bean
    Shipping shipping() {
        return new Shipping();
    }

    public static ConfigurableApplicationContext start(String url, String user) {
        return new SpringApplicationBuilder(Shop.class).web(WebApplicationType.NONE).run(
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + user, "--spring.datasource.password=",
                "--spring.modulith.events.jdbc.schema-initialization.enabled=true",
                "--spring.task.execution.pool.core-size=8", "--logging.level.root=OFF", "--spring.main.banner-mode=off");
    }

    public static void publish(ConfigurableApplicationContext app, long order) {
        new TransactionTemplate(app.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(tx -> ((ApplicationEventPublisher) app).publishEvent(new OrderPaid(order)));
    }

    public static void resubmitFailed(ConfigurableApplicationContext app) {
        app.getBean(FailedEventPublications.class).resubmit(ResubmissionOptions.defaults());
    }

    public static String statuses(ConfigurableApplicationContext app) {
        return app.getBean(JdbcTemplate.class).queryForList("SELECT status AS s, COUNT(*) AS n FROM event_publication GROUP BY status ORDER BY status")
                .stream().map(r -> r.get("s") + "=" + r.get("n")).toList().toString();
    }

    public static int count(ConfigurableApplicationContext app, String status) {
        return app.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM event_publication WHERE status = ?", Integer.class, status);
    }

    public static void await(ConfigurableApplicationContext app, String status, int expected) throws Exception {
        long end = System.nanoTime() + 60_000_000_000L;
        while (count(app, status) != expected) {
            if (System.nanoTime() > end) throw new IllegalStateException("waited for " + status + "=" + expected + ", have " + statuses(app));
            Thread.sleep(20);
        }
    }
}
