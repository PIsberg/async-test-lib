package com.example;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Nested;
import se.deversity.asynctest.AsyncTest;

/**
 * Minimal controls for the CompletableFutureCompletionLeakDetector finding on Jdbi's ConfigCaches:
 * an entry allocated before putIfAbsent and dropped when it loses is not a leak. No Jdbi here.
 */
class DiscardedFutureTest {
    static final class Entry {
        final CompletableFuture<Integer> value = new CompletableFuture<>();
    }

    /** Correct: only the winner's future is ever visible to anyone, and it is completed. */
    static class LoserDropped {
        final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

        @AsyncTest(threads = 4, invocations = 50, detectAll = true)
        void body() {
            Entry mine = new Entry();
            Entry existing = cache.putIfAbsent("k", mine);
            if (existing == null) {
                mine.value.complete(42);
            } else {
                existing.value.join();
            }
        }
    }

    /** Correct twin that allocates nothing it does not complete. */
    static class NothingDropped {
        @AsyncTest(threads = 4, invocations = 50, detectAll = true)
        void body() {
            Entry mine = new Entry();
            mine.value.complete(42);
            mine.value.join();
        }
    }

    /** The bug: the published future is waited on and never completed. */
    static class PublishedNeverCompleted {
        final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

        @AsyncTest(threads = 4, invocations = 5, detectAll = true)
        void body() throws Exception {
            Entry mine = new Entry();
            Entry existing = cache.putIfAbsent("k", mine);
            try {
                (existing == null ? mine : existing).value.get(1, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expected) {
                // nobody completes it
            }
        }
    }

    @Nested
    class Drop extends LoserDropped {
    }

    @Nested
    class Clean extends NothingDropped {
    }

    @Nested
    class Bug extends PublishedNeverCompleted {
    }
}
