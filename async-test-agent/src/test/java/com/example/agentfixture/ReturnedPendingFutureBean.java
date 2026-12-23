package com.example.agentfixture;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Futures returned to a caller that never waits for them (#1741).
 *
 * <p>{@link #lookup(boolean)} is the defect: on its error path it returns a future it never
 * completes. The rest are correct and must stay silent: a request whose reply future a getter hands
 * out, which is pending until a reply comes (Apache Ratis's {@code PendingClientRequest} shape), and a
 * cache that builds an entry in a helper and drops it when {@code putIfAbsent} loses (#1735).
 */
public final class ReturnedPendingFutureBean {

    private final Map<String, CompletableFuture<String>> cache = new ConcurrentHashMap<>();

    /**
     * {@return the answer, or on failure a future nobody will ever complete}
     *
     * @param fail whether the backend fails
     */
    public CompletableFuture<String> lookup(boolean fail) {
        CompletableFuture<String> answer = new CompletableFuture<>();
        if (fail) {
            return answer; // the bug: should completeExceptionally
        }
        answer.complete("found");
        return answer;
    }

    /**
     * {@return {@link #lookup} through a generic type, whose lambda compiles to a method returning
     * {@code Object} (#1804)}
     *
     * @param fail whether the backend fails
     */
    public Object lookupGenerically(boolean fail) {
        return supplied(() -> {
            CompletableFuture<String> answer = new CompletableFuture<>();
            if (!fail) {
                answer.complete("found");
            }
            return answer;
        });
    }

    private static Object supplied(Supplier<Object> supplier) {
        return supplier.get();
    }

    /** A request waiting for its reply, built with its future. */
    public static final class Request {
        private final CompletableFuture<String> reply = new CompletableFuture<>();

        /** {@return the future the reply completes} */
        public CompletableFuture<String> replyFuture() {
            return reply;
        }

        /** {@return the same future, as a generic getter compiles} */
        public Object replyAsObject() {
            return reply;
        }
    }

    /** {@return a new request} */
    public Request send() {
        return new Request();
    }

    /**
     * {@return the cached value for {@code key}, built once}
     *
     * @param key the key
     */
    public CompletableFuture<String> cached(String key) {
        CompletableFuture<String> entry = newEntry();
        CompletableFuture<String> present = cache.putIfAbsent(key, entry);
        if (present != null) {
            return present;
        }
        entry.complete("value of " + key);
        return entry;
    }

    private CompletableFuture<String> newEntry() {
        return new CompletableFuture<>();
    }
}
