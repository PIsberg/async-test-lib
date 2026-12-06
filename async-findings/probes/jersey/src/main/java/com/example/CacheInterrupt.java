package com.example;

import java.util.concurrent.*;
import org.glassfish.jersey.internal.util.collection.Cache;

/** Thread A computes a key slowly; thread B waits for it and is interrupted. B should keep its interrupt flag. */
public final class CacheInterrupt {
    public static void main(String[] a) throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        var cache = new Cache<String, String>(k -> { started.countDown(); try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } return "v"; });
        var A = new Thread(() -> cache.apply("k")); A.start(); started.await();
        var result = new ConcurrentLinkedQueue<String>();
        var B = new Thread(() -> { try { cache.apply("k"); result.add("returned"); } catch (RuntimeException e) { result.add("threw " + e.getCause().getClass().getSimpleName() + ", interrupt flag afterwards=" + Thread.currentThread().isInterrupted()); } });
        B.start(); Thread.sleep(300); B.interrupt(); B.join(5000);
        release.countDown(); A.join();
        System.out.println("RESULT cache-interrupt " + result);
    }
}
