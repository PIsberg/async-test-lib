package com.example;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.concurrent.atomic.AtomicInteger;

/** The beans the probe races on; each counts what the container did to it. */
public class Beans {
    static final AtomicInteger appBuilt = new AtomicInteger(), singletonBuilt = new AtomicInteger(), produced = new AtomicInteger(),
            requestBuilt = new AtomicInteger(), requestDestroyed = new AtomicInteger(), observed = new AtomicInteger();

    static void slowly() {
        try {
            Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @ApplicationScoped
    public static class App {
        private String ready;

        @PostConstruct
        void init() {
            appBuilt.incrementAndGet();
            slowly();
            ready = "ready";
        }

        public String ready() {
            return ready;
        }
    }

    @Singleton
    public static class One {
        String ready;

        @PostConstruct
        void init() {
            singletonBuilt.incrementAndGet();
            slowly();
            ready = "ready";
        }

        public String ready() {
            return ready;
        }
    }

    public static class Resource {
    }

    @ApplicationScoped
    public static class Factory {
        @Produces
        @Singleton
        Resource resource() {
            produced.incrementAndGet();
            slowly();
            return new Resource();
        }
    }

    @RequestScoped
    public static class Request {
        private String owner;

        @PostConstruct
        void init() {
            requestBuilt.incrementAndGet();
        }

        @PreDestroy
        void end() {
            requestDestroyed.incrementAndGet();
        }

        public String claim(String name) {
            if (owner == null) owner = name;
            return owner;
        }
    }

    public record Ping(int n) {
    }

    @Dependent
    public static class Listener {
        @Inject
        App app;

        void on(@ObservesAsync Ping ping) {
            observed.incrementAndGet();
        }
    }
}
