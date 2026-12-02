package com.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/** E39: the plain miss-only memoizing form, get then null check then put, of a fresh object; the form #1634 demoted to a PROMPT. */
class MemoPlainControlTest {
    static final class Holder { volatile boolean ready; }

    private final Map<String, Holder> plain = new ConcurrentHashMap<>();

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e39MemoPlainGetNullPut() {
        Holder h = plain.get("k");
        if (h == null) {
            h = new Holder();
            plain.put("k", h);
        }
        synchronized (h) { h.ready = true; }
    }
}
