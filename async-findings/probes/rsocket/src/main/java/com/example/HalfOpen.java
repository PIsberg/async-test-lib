package com.example;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * The client loses its connection and resumes while the server has not noticed anything. {@code -Dlinger} ms later the
 * server sees its old socket close. A request stream runs throughout; request-responses are tried at each stage.
 * -Ddrops=1 -Dlinger=2000
 */
public final class HalfOpen {
    public static void main(String[] args) throws Exception {
        System.setProperty("half", "true");
        int drops = Integer.getInteger("drops", 1), linger = Integer.getInteger("linger", 2000), items = Integer.getInteger("items", 10_000);
        try (var echo = new Echo()) {
            List<Integer> got = Collections.synchronizedList(new ArrayList<>());
            var error = new AtomicReference<String>();
            echo.client.requestStream(DefaultPayload.create(Integer.toString(items))).map(Echo::text)
                    .subscribe(t -> got.add(Integer.parseInt(t)), e -> error.set(e.toString()));
            Thread.sleep(1000);
            report(echo, "before", got, error);
            for (int d = 1; d <= drops; d++) {
                echo.half.abandon();
                Thread.sleep(linger);
                report(echo, "drop " + d + ", resumed, server still holds the old socket", got, error);
                int closed = echo.half.release();
                Thread.sleep(linger);
                report(echo, "drop " + d + ", after the server saw " + closed + " old socket(s) close", got, error);
            }
        }
        System.exit(0);
    }

    private static void report(Echo echo, String stage, List<Integer> got, AtomicReference<String> error) {
        String reply;
        try {
            reply = echo.client.requestResponse(DefaultPayload.create("x")).map(Echo::text).block(Duration.ofSeconds(5));
        } catch (Exception e) {
            reply = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        var copy = List.copyOf(got);
        int distinct = new HashSet<>(copy).size(), max = copy.stream().mapToInt(Integer::intValue).max().orElse(-1);
        System.out.println("RESULT " + stage + ": stream items=" + copy.size() + " missing=" + (max + 1 - distinct) + " repeated=" + (copy.size() - distinct)
                + " stream error=" + error.get() + ", request-response=" + reply + ", client disposed=" + echo.client.isDisposed());
    }
}
