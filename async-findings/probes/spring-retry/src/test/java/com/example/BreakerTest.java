package com.example;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.springframework.retry.RecoveryCallback;
import org.springframework.retry.RetryCallback;
import org.springframework.retry.policy.CircuitBreakerRetryPolicy;
import org.springframework.retry.policy.SimpleRetryPolicy;
import org.springframework.retry.support.DefaultRetryState;
import org.springframework.retry.support.RetryTemplate;
import se.deversity.asynctest.AsyncTest;

/** Eight workers call one stateful circuit breaker key against a failing service. No assertion; exceptions counted. */
class BreakerTest {
    static final RetryTemplate template = new RetryTemplate();
    static final ConcurrentHashMap<String, LongAdder> exceptions = new ConcurrentHashMap<>();

    static {
        var policy = new CircuitBreakerRetryPolicy(new SimpleRetryPolicy(3));
        policy.setOpenTimeout(2000);
        policy.setResetTimeout(100);
        template.setRetryPolicy(policy);
    }

    @AsyncTest(threads = 8, invocations = 5000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void callFailingService() {
        try {
            template.execute((RetryCallback<String, RuntimeException>) ctx -> {
                throw new IllegalStateException("down");
            }, (RecoveryCallback<String>) ctx -> "fallback", new DefaultRetryState("service"));
        } catch (IllegalStateException expected) {
            // below the attempt limit the exception is rethrown
        } catch (RuntimeException e) {
            exceptions.computeIfAbsent(e.getClass().getSimpleName(), k -> new LongAdder()).increment();
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT unexpected exceptions " + new java.util.TreeMap<>(exceptions));
    }
}
