package com.example.agentfixture;

import org.slf4j.MDC;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Writes an audit entry for the caller's tenant on a pool, the way a service hands request work
 * to a background executor (#2187). The tenant travels in SLF4J's MDC or in an
 * {@code InheritableThreadLocal}; nothing is recorded by hand. Woven with {@code collections=true},
 * the {@code submit} hands the pool a task wrapper that carries what the submitter had.
 */
public class TenantAudit implements AutoCloseable {

    /** The tenant, for code that keeps it in an inheritable thread-local rather than the MDC. */
    private static final InheritableThreadLocal<String> TENANT = new InheritableThreadLocal<>();

    private final ExecutorService pool = Executors.newFixedThreadPool(1);
    private final Queue<String> entries = new ConcurrentLinkedQueue<>();

    /** Starts the pool's worker now, before any caller has a tenant, as a long-lived pool has. */
    public TenantAudit() {
        try {
            pool.submit(() -> { }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Puts the tenant in the MDC and audits on the pool: the task reads an MDC the pool thread
     * never had, so the entry is written for no tenant.
     *
     * @throws Exception if the task fails
     */
    public void auditLosingTheMdc() throws Exception {
        MDC.put("tenantId", Thread.currentThread().getName());
        try {
            pool.submit(() -> entries.add("audit for " + MDC.get("tenantId"))).get();
        } finally {
            MDC.remove("tenantId");
        }
    }

    /**
     * The same audit with the MDC copied into the task and cleared after, as a propagating
     * executor wrapper does.
     *
     * @throws Exception if the task fails
     */
    public void auditCopyingTheMdc() throws Exception {
        MDC.put("tenantId", Thread.currentThread().getName());
        try {
            Map<String, String> context = MDC.getCopyOfContextMap();
            pool.submit(() -> {
                MDC.setContextMap(context);
                try {
                    entries.add("audit for " + MDC.get("tenantId"));
                } finally {
                    MDC.clear();
                }
            }).get();
        } finally {
            MDC.remove("tenantId");
        }
    }

    /**
     * Sets the tenant in an inheritable thread-local and audits on the pool: the worker started
     * before any tenant was set, so it inherited none.
     *
     * @throws Exception if the task fails
     */
    public void auditTrustingTheInheritable() throws Exception {
        TENANT.set(Thread.currentThread().getName());
        try {
            pool.submit(() -> entries.add("audit for " + TENANT.get())).get();
        } finally {
            TENANT.remove();
        }
    }

    @Override
    public void close() throws InterruptedException {
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);
    }
}
