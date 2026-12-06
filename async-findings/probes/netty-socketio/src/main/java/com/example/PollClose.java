package com.example;

import java.net.URI;
import java.net.http.*;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.concurrent.TimeUnit;

/** One long-polling session by hand: with a poll waiting, the client posts a close packet. Is the poll answered? */
public final class PollClose {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run());
        System.exit(0);
    }

    public static String run() throws Exception {
        try (var server = new Server(io -> { })) {
            var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            String base = "http://127.0.0.1:" + server.port + "/socket.io/?EIO=4&transport=polling";
            String open = http.send(HttpRequest.newBuilder(URI.create(base)).build(), BodyHandlers.ofString()).body();
            String url = base + "&sid=" + open.split("\"sid\":\"")[1].split("\"")[0];
            http.send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString("40")).build(), BodyHandlers.ofString());
            http.send(HttpRequest.newBuilder(URI.create(url)).build(), BodyHandlers.ofString());
            var waiting = http.sendAsync(HttpRequest.newBuilder(URI.create(url)).build(), BodyHandlers.ofString());
            Thread.sleep(500);
            var closed = http.send(HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString("1")).build(), BodyHandlers.ofString());
            try {
                var answer = waiting.get(10, TimeUnit.SECONDS);
                return "close post " + closed.statusCode() + ", waiting poll answered " + answer.statusCode() + " " + answer.body();
            } catch (java.util.concurrent.TimeoutException e) {
                waiting.cancel(true);
                return "close post " + closed.statusCode() + ", waiting poll still unanswered after 10 s";
            }
        }
    }
}
