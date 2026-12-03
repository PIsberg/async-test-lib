package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.undertow.server.session.InMemorySessionManager;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Every body logs a user in and then sends logout, session-id rotation, a write and a read with the
 * same cookie at once. Once a logout has been answered "out", neither the old cookie nor a cookie a
 * concurrent rotation handed out may reach the session, and nobody may ever read another user.
 */
class UndertowSessionProbeTest {
    static SessionServer app;
    static ExecutorService pool;
    static final AtomicInteger bodies = new AtomicInteger(), loggedOut = new AtomicInteger(), rotated = new AtomicInteger(),
            survivedOld = new AtomicInteger(), survivedNew = new AtomicInteger(), otherUser = new AtomicInteger();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        app = new SessionServer(new InMemorySessionManager("probe"));
        pool = Executors.newFixedThreadPool(32);
    }

    static CompletableFuture<SessionServer.Reply> send(String path, String cookie) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return app.get(path, cookie);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, pool);
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 180000)
    void logoutRacesRotation() {
        String user = "u" + bodies.incrementAndGet();
        try {
            String cookie = app.get("/login?user=" + user, null).cookie();
            var rotate = send("/rotate", cookie);
            var out = send("/logout", cookie);
            var write = send("/write", cookie);
            var read = send("/who", cookie);
            SessionServer.Reply r = rotate.join(), o = out.join();
            write.join();
            String seen = read.join().body();
            if (seen.startsWith("user=") && !seen.equals("user=" + user)) otherUser.incrementAndGet();
            if (r.body().equals("rotated")) rotated.incrementAndGet();
            if (o.body().equals("out")) {
                loggedOut.incrementAndGet();
                if (app.get("/who", cookie).body().startsWith("user=")) survivedOld.incrementAndGet();
                if (r.cookie() != null && app.get("/who", r.cookie()).body().startsWith("user=")) survivedNew.incrementAndGet();
            }
        } catch (Exception e) {
            failures.merge(e.toString(), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("PROBE undertow bodies=" + bodies + " loggedOut=" + loggedOut + " rotated=" + rotated + " sessionAliveByOldCookie="
                + survivedOld + " sessionAliveByRotatedCookie=" + survivedNew + " otherUsersData=" + otherUser
                + " sessionsLeft=" + app.manager.getAllSessions().size() + " failures=" + failures);
        pool.shutdownNow();
        app.close();
        assertEquals(0, survivedOld.get() + survivedNew.get(), "a session outlived its logout");
        assertEquals(0, otherUser.get(), "a user read another user");
    }
}
