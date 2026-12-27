package com.example.agentfixture;

import com.sun.net.httpserver.Headers;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** Headers of the JDK's HTTP server used as a handler does, through the methods they declare themselves (#2309). */
public class HttpHeadersBean {

    /** The ways a thread uses them. */
    public enum Use { SET, ADD, SET_BY_REFERENCE, GET_FIRST_BESIDE_A_SET }

    /** How many threads use one bean: one of them writes while the others read. */
    public static final int THREADS = 4;

    private final Headers headers = new Headers();
    private final AtomicInteger uses = new AtomicInteger();

    /** Uses the headers without a lock. */
    public void use(Use use) {
        switch (use) {
            case SET -> headers.set("Content-Type", "text/plain");
            case ADD -> headers.add("Vary", "Accept");
            case SET_BY_REFERENCE -> {
                BiConsumer<String, String> set = headers::set;
                set.accept("Content-Type", "text/plain");
            }
            case GET_FIRST_BESIDE_A_SET -> {
                if (uses.getAndIncrement() % THREADS == 0) {
                    headers.set("Content-Type", "text/plain");
                } else {
                    headers.getFirst("Content-Type");
                }
            }
        }
    }

    /** Only reads. */
    public void read() {
        headers.getFirst("Content-Type");
    }

    /** As {@link #use}, one thread at a time. */
    public void useUnderALock(Use use) {
        synchronized (headers) {
            use(use);
        }
    }

    /** {@return the first value of a header that was set, added to, and is read back} */
    public static String readBack() {
        Headers headers = new Headers();
        headers.set("content-type", "old");
        headers.set("Content-Type", "text/plain");
        headers.add("content-type", "text/html");
        return headers.getFirst("CONTENT-TYPE") + headers.get("Content-type").size() + headers.getFirst("None");
    }
}
