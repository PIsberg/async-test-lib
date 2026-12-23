package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Audits on a long-lived pool for a tenant kept in a {@code ScopedValue} (#2187). The fixtures are
 * compiled for Java 21, where {@code ScopedValue} is a preview API, so the calls that name it are in
 * a class the test generates and defines here through {@link #lookup()}; this class only hands the
 * read to the pool, through a woven {@code submit}.
 */
public class ScopedTenantAudit implements AutoCloseable {

    private final ExecutorService pool = Executors.newFixedThreadPool(1);

    /** Starts the pool's worker now, before any caller binds a tenant. */
    public ScopedTenantAudit() {
        try {
            pool.submit(() -> { }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@return a lookup that defines classes in this package, where the agent weaves them} */
    public static MethodHandles.Lookup lookup() {
        return MethodHandles.lookup();
    }

    /**
     * Runs {@code read} on the pool and returns what it saw.
     *
     * @param read the read the task makes
     * @return what the task read
     * @throws Exception if the task fails
     */
    public Object audit(Supplier<Object> read) throws Exception {
        return pool.submit(read::get).get();
    }

    @Override
    public void close() throws InterruptedException {
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);
    }
}
