package com.example;

import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Agent-free, server-free repro of the check-then-act in
 * org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientBodyPublisher: contentLength() tests the
 * non-volatile field "stream" and then dereferences it again with no lock, while close() (synchronized) sets it to null.
 * The JDK HttpClient calls contentLength() on its own thread, the CXF caller thread calls close().
 * Usage: java -Diterations=2000000 -cp ... com.example.PublisherRace
 */
public final class PublisherRace {
    public static void main(String[] a) throws Exception {
        int n = Integer.getInteger("iterations", 2_000_000);
        Class<?> pub = Class.forName("org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientBodyPublisher");
        Class<?> wos = Class.forName("org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientWrappedOutputStream");
        var uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe"); uf.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) uf.get(null);
        Object stream = unsafe.allocateInstance(wos);          // only its long field contentLen is read
        Constructor<?> ctor = pub.getDeclaredConstructors()[0]; ctor.setAccessible(true);
        Method contentLength = pub.getDeclaredMethod("contentLength"); contentLength.setAccessible(true);
        Method close = pub.getDeclaredMethod("close"); close.setAccessible(true);
        var ex = Executors.newFixedThreadPool(2);
        long npe = 0, other = 0;
        for (int i = 0; i < n; i++) {
            Object p = ctor.newInstance(stream, null);
            var start = new CyclicBarrier(2);
            var closer = ex.submit(() -> { start.await(); close.invoke(p); return null; });
            var reader = ex.submit(() -> { start.await(); try { contentLength.invoke(p); return null; } catch (InvocationTargetException e) { return e.getCause(); } });
            Object r = reader.get(); closer.get();
            if (r instanceof NullPointerException e) { npe++; if (npe == 1) System.out.println("first: " + e.getMessage()); }
            else if (r != null) other++;
        }
        System.out.println("RESULT iterations=" + n + " npe=" + npe + " other=" + other);
        ex.shutdownNow();
    }
}
