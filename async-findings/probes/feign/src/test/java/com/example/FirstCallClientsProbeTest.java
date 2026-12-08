package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import feign.Feign;
import feign.Request;
import feign.http2client.Http2Client;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Sixteen threads make the first call through a fresh Http2Client whose Options differ from the wrapped client's, so a
 * request-scoped java.net.http.HttpClient is built for them. One should be built per round. Each HttpClient starts a
 * thread named HttpClient-(id)-SelectorManager, with ids from a global counter, so the threads with a higher id than
 * any before the round are the clients that round built (a dropped one may already be gone, so this undercounts).
 */
class FirstCallClientsProbeTest {
    static final Pattern SELECTOR = Pattern.compile("HttpClient-(\\d+)-SelectorManager");
    static Srv srv;
    static volatile Api api;
    static long highestBefore;
    static final LongAdder rounds = new LongAdder();
    static final LongAdder extraClients = new LongAdder();
    static final LongAdder roundsWithNone = new LongAdder();
    static int worst;

    static long highestClientId() {
        long max = -1;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            Matcher m = SELECTOR.matcher(t.getName());
            if (m.matches()) max = Math.max(max, Long.parseLong(m.group(1)));
        }
        return max;
    }

    static int clientsAbove(long id) {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            Matcher m = SELECTOR.matcher(t.getName());
            if (m.matches() && Long.parseLong(m.group(1)) > id) n++;
        }
        return n;
    }

    @BeforeAll
    static void start() throws Exception {
        srv = new Srv();
    }

    @BeforeEachInvocation
    void freshProxy() {
        // 5 s connect timeout, unlike the 10 s of the HttpClient that new Http2Client() wraps
        api = Feign.builder().client(new Http2Client())
                .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true))
                .target(Api.class, srv.url());
        highestBefore = highestClientId();
    }

    @AsyncTest(threads = 16, invocations = 50, timeoutMs = 300_000, useVirtualThreads = false)
    void firstCall() {
        api.get("x", "q");
    }

    @AfterEachInvocation
    void clientsBuilt() {
        int built = clientsAbove(highestBefore);
        rounds.increment();
        if (built == 0) roundsWithNone.increment();
        if (built > 1) extraClients.add(built - 1);
        worst = Math.max(worst, built);
    }

    @AfterAll
    static void verify() throws Exception {
        System.out.println("RESULT rounds=" + rounds.sum() + " extra HttpClients=" + extraClients.sum()
                + " most in one round=" + worst + " rounds where none was seen=" + roundsWithNone.sum());
        srv.close();
        assertEquals(0, extraClients.sum(), "HttpClients built beyond one per round");
    }
}
