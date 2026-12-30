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
