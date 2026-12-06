package com.example;

import java.net.URI;
import java.net.http.*;
import java.util.concurrent.*;

/** What the server actually writes for one sendEvent("n", 7), read with a plain WebSocket. */
public final class Wire {
    public static void main(String[] args) throws Exception {
        try (var server = new Server(io -> io.addConnectListener(c -> {
            c.sendEvent("n", 7);
            c.sendEvent("s", "text");
        }))) {
            var done = new CountDownLatch(1);
            HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + server.port + "/socket.io/?EIO=4&transport=websocket"),
                    new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                            System.out.println("RESULT wire " + data);
                            if (data.toString().startsWith("0")) ws.sendText("40", true);
                            ws.request(1);
                            return null;
                        }
                    }).get(10, TimeUnit.SECONDS);
            done.await(3, TimeUnit.SECONDS);
        }
        System.exit(0);
    }
}
