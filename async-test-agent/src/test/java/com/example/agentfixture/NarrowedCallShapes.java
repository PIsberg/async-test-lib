package com.example.agentfixture;

import com.sun.net.httpserver.Headers;

import java.nio.MappedByteBuffer;
import java.util.List;
import java.util.PrimitiveIterator;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/** Uses each result as what the JDK type says it is. */
public final class NarrowedCallShapes {

    private NarrowedCallShapes() {
    }

    public static ForkJoinTask<Integer> submit(ForkJoinPool pool, Callable<Integer> task) {
        return pool.submit(task);
    }

    public static void submitAndForget(ForkJoinPool pool, Runnable task) {
        pool.submit(task);
    }

    public static ConcurrentHashMap.KeySetView<String, String> keys(ConcurrentHashMap<String, String> map) {
        return map.keySet();
    }

    public static Supplier<ConcurrentHashMap.KeySetView<String, String>> keysLater(ConcurrentHashMap<String, String> map) {
        return map::keySet;
    }

    public static Function<ConcurrentHashMap<String, String>, ConcurrentHashMap.KeySetView<String, String>> keysOfAny() {
        return ConcurrentHashMap::keySet;
    }

    public static <T extends Delayed> long delayOfTheFirst(DelayQueue<T> queue, T added) {
        queue.put(added);
        return queue.poll().getDelay(TimeUnit.SECONDS);
    }

    public static <T extends Delayed> long delayIfAny(DelayQueue<T> queue) {
        T first = queue.poll();
        return first == null ? -1 : first.getDelay(TimeUnit.SECONDS);
    }

    public static MappedByteBuffer flip(MappedByteBuffer buffer) {
        return buffer.flip();
    }

    public static boolean removeHeader(Headers headers, String name, List<String> values) {
        return headers.remove(name, values);
    }

    public static List<String> replaceHeader(Headers headers, String name, List<String> values) {
        headers.remove(name);
        headers.put(name, values);
        return headers.get(name);
    }

    public static int next(PrimitiveIterator.OfInt numbers) {
        return numbers.next();
    }
}
