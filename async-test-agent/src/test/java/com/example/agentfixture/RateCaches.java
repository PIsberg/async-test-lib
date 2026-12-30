package com.example.agentfixture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Caches in a {@code ConcurrentHashMap} whose functions wait, and caches that wait outside the map
 * (#2325). It records nothing: the woven map calls and the calls the functions make are the only feed.
 */
public final class RateCaches {

    private static final ConcurrentHashMap<String, Integer> SLEEPY = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, Integer> WAITING = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> TEMPLATES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> LOADED = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<Integer>> PENDING = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<Integer>> HISTORY = new ConcurrentHashMap<>();
    private static final ConcurrentSkipListMap<String, Integer> SORTED = new ConcurrentSkipListMap<>();
    private static final ConcurrentHashMap<String, Integer> AUDITED = new ConcurrentHashMap<>();
    private static final AtomicInteger AT_THE_AUDIT = new AtomicInteger();
    private static final List<String> AUDIT = new ArrayList<>();
    private static final Ledger LEDGER = new Ledger();

    private RateCaches() {
    }

    /** The bug: the fetch runs with the key's bin locked. */
    public static int fetchedInComputeIfAbsent() {
        return SLEEPY.computeIfAbsent("EUR", currency -> fetch());
    }

    /** The bug: the function waits for a task on another thread. */
    public static int awaitedInMerge() {
        return WAITING.merge("EUR", 1, (old, more) -> {
            FutureTask<Integer> task = new FutureTask<>(RateCaches::fetch);
            new Thread(task).start();
            try {
                return task.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return old;
            } catch (ExecutionException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** A smaller one: the function reads a file. */
    public static String readInCompute(Path template) {
        return TEMPLATES.compute("mail", (name, old) -> {
            try {
                return Files.readString(template);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /**
     * A bug as well: the function enters a block another thread is in. Every thread has a key of its own, and none leaves the block
     * before all of them are at it, or 200 ms have passed.
     *
     * @param threads how many threads call this in a round
     */
    public static int auditedInCompute(int threads) {
        return AUDITED.compute(Thread.currentThread().getName(), (currency, old) -> {
            AT_THE_AUDIT.incrementAndGet();
            synchronized (AUDIT) {
                untilAllAreAt(AT_THE_AUDIT, threads);
                return AUDIT.size();
            }
        });
    }

    /**
     * The same with a method that is {@code synchronized}.
     *
     * @param threads how many threads call this in a round
     */
    public static int bookedInCompute(int threads) {
        return AUDITED.compute(Thread.currentThread().getName(), (currency, old) -> {
            LEDGER.booking.incrementAndGet();
            return LEDGER.book(threads);
        });
    }

    private static void untilAllAreAt(AtomicInteger place, int threads) {
        long deadline = System.nanoTime() + 200_000_000L;
        while (place.get() % threads != 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static final class Ledger {
        private final AtomicInteger booking = new AtomicInteger();
        private int entries;

        synchronized int book(int threads) {
            untilAllAreAt(booking, threads);
            entries++;
            return entries;
        }
    }

    /** Correct: the function calls a synchronized method of an object no other thread uses. */
    public static int bookedInALedgerOfItsOwn() {
        return AUDITED.compute(Thread.currentThread().getName(), (currency, old) -> new Ledger().book(1));
    }

    /** Correct: the function enters a block no other thread uses. */
    public static int countedInCompute() {
        List<Integer> own = new ArrayList<>();
        return HISTORY.compute("USD", (currency, seen) -> {
            synchronized (own) {
                own.add(1);
                return own;
            }
        }).size();
    }

    /** Correct: fetched first, stored after. */
    public static int fetchedBefore() {
        Integer known = LOADED.get("EUR");
        if (known != null) {
            return known;
        }
        int fetched = fetch();
        return LOADED.computeIfAbsent("EUR", currency -> fetched);
    }

    /** Correct: the function stores a future, and the caller waits for it. */
    public static int fetchedByAFuture() {
        return PENDING.computeIfAbsent("EUR",
                currency -> CompletableFuture.supplyAsync(RateCaches::fetch, work -> new Thread(work).start())).join();
    }

    /** Correct: the function stays in memory. */
    public static int rememberedInMemory() {
        return HISTORY.compute("EUR", (currency, seen) -> {
            List<Integer> next = seen == null ? new ArrayList<>() : new ArrayList<>(seen);
            next.add(1);
            return next.size() > 8 ? new ArrayList<>() : next;
        }).size();
    }

    /** Correct: a sorted map runs the function without a lock. */
    public static int fetchedInASortedMap() {
        return SORTED.computeIfAbsent("EUR", currency -> fetch());
    }

    private static int fetch() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }
}
