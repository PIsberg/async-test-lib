package com.example.regressions.openfeign;

// caught-by #2026: INVARIANT

import feign.Feign;
import feign.Param;
import feign.Request;
import feign.RequestLine;
import feign.http2client.Http2Client;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.net.http.HttpClient;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.example.regressions.openfeign.Runs.causeChain;
import static com.example.regressions.openfeign.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenFeign 13.19, {@code feign-java11} {@code Http2Client}: the first calls made at once with
 * {@code Request.Options} that differ from the wrapped client's each build a {@code java.net.http.HttpClient}
 * of their own, with its selector thread and connection pool, where one was meant to serve them all
 * (async-findings report 145, defect 2, #2026). {@code Http2Client.getOrCreateClient} is get, then
 * build, then put on a {@code ConcurrentHashMap}; one client wins the map and the others serve one
 * call each. The report saw 16 clients for 16 racing callers in 9 of 10 rounds.
 *
 * <p>Each round has a new {@code Http2Client} whose wrapped client keeps the 10 s connect timeout of
 * {@code new Http2Client()}, and a proxy whose {@code Options} ask for 5 s, as in the report. Eight
 * workers make their first call at once, and each reply must be its own path. The JDK numbers every
 * {@code HttpClient} it builds, so the clients built in the round are the difference between the
 * numbers of two clients the test builds before and after it; there must be 1. This allows 20
 * rounds, and the runner stops at the first failing round. The twin is the same workload with the
 * first call of each round made by one worker before the others, as a warm-up would.
 */
class RacingFirstCallersTest {

    private static final int THREADS = 8;
    private static final Pattern CLIENT_NUMBER = Pattern.compile("\\((\\d+)\\)$");

    interface Echo {
        @RequestLine("GET /echo/{id}")
        String get(@Param("id") String id);
    }

    private record Round(Echo api, long numberBefore) {
    }

    /** The number the JDK gave a client built now: {@code HttpClientImpl.toString()} ends with it. */
    private static long nextClientNumber() {
        try (HttpClient probe = HttpClient.newHttpClient()) {
            Matcher number = CLIENT_NUMBER.matcher(probe.toString());
            if (!number.find()) {
                throw new IllegalStateException("cannot read the client number from " + probe);
            }
            return Long.parseLong(number.group(1));
        }
    }

    private static void run(boolean warmUp, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Round> perRound = new ConcurrentHashMap<>();
        try (EchoServer server = new EchoServer()) {
            AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                boolean first = body % THREADS == 0;
                Round r = perRound.computeIfAbsent(round, n -> {
                    Echo api = Feign.builder().client(new Http2Client())
                            .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true))
                            .target(Echo.class, server.url());
                    return new Round(api, nextClientNumber());
                });
                AsyncTestContext.rendezvous(); // the round's proxy is built
                String id = "r" + round + "-" + body;
                if (warmUp) {
                    if (first) {
                        reply(r.api(), id);
                    }
                    AsyncTestContext.rendezvous(); // the warm-up call is done
                    if (!first) {
                        reply(r.api(), id);
                    }
                } else {
                    reply(r.api(), id);
                }
                AsyncTestContext.rendezvous(); // every first call is done
                if (first) {
                    long built = nextClientNumber() - r.numberBefore() - 1;
                    perRound.remove(round);
                    if (built != 1) {
                        throw new AssertionError(THREADS + " first callers of one Http2Client built " + built
                                + " HttpClients for one Options in round " + round + ", 1 expected");
                    }
                }
            });
        }
    }

    private static void reply(Echo api, String id) {
        String got = api.get(id);
        if (!("/echo/" + id).equals(got)) {
            throw new AssertionError("the call for " + id + " got " + got);
        }
    }

    @Test
    void racingFirstCallersBuildOneHttpClientEach() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 20));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("first callers of one Http2Client built") && !chain.contains("built 1 HttpClients"), chain);
    }

    @Test
    void aWarmUpCallBuildsTheOneHttpClientTheOthersShare() throws Throwable {
        run(true, 10);
    }
}
