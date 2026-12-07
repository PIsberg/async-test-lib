package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * HttpClientHTTPConduit.HttpClientBodyPublisher: the JDK HttpClient calls contentLength() on its own thread while the
 * CXF caller thread may close() the publisher. contentLength() must never throw. Each round makes 1,000 publishers;
 * the two threads meet at each one, and one closes it while the other asks it for its content length. Run with -Xint (the JIT merges
 * the two reads of the field into one, which hides the window once the method is compiled, so the failure shows
 * in the first calls after start-up).
 */
class PublisherRaceProbeTest {
    static final int PER_ROUND = 1_000;
    static Constructor<?> ctor;
    static Method contentLength, close;
    static Object stream;
    static final Object[] publishers = new Object[PER_ROUND];
    static final AtomicInteger slots = new AtomicInteger(), calls = new AtomicInteger(), npe = new AtomicInteger();
    static final AtomicInteger arrived = new AtomicInteger();

    @BeforeAll
    static void reflect() throws Exception {
        Class<?> pub = Class.forName("org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientBodyPublisher");
        Class<?> wos = Class.forName("org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientWrappedOutputStream");
        var uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        stream = ((sun.misc.Unsafe) uf.get(null)).allocateInstance(wos); // only its contentLen field is read
        ctor = pub.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        contentLength = pub.getDeclaredMethod("contentLength");
        contentLength.setAccessible(true);
        close = pub.getDeclaredMethod("close");
        close.setAccessible(true);
    }

    @BeforeEachInvocation
    void newPublishers() throws Exception {
        for (int i = 0; i < PER_ROUND; i++) publishers[i] = ctor.newInstance(stream, null);
        arrived.set(0);
    }

    @AsyncTest(threads = 2, invocations = 300, timeoutMs = 600_000, useVirtualThreads = false)
    void closeWhileTheClientAsksForTheLength() throws Exception {
        boolean closer = slots.getAndIncrement() % 2 == 0;
        for (int i = 0; i < PER_ROUND; i++) {
            Object p = publishers[i];
            // both threads meet at every publisher, so close() and contentLength() overlap on the same one
            arrived.incrementAndGet();
            while (arrived.get() < 2 * (i + 1)) Thread.onSpinWait();
            if (closer) {
                close.invoke(p);
            } else {
                calls.incrementAndGet();
                try {
                    contentLength.invoke(p);
                } catch (InvocationTargetException e) {
                    if (e.getCause() instanceof NullPointerException) npe.incrementAndGet();
                }
            }
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT contentLength calls=" + calls + " that threw NullPointerException=" + npe);
        assertEquals(0, npe.get(), "contentLength() calls that failed because close() nulled the stream");
    }
}
