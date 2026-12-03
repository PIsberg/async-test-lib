package com.example;

import io.undertow.Undertow;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.session.InMemorySessionManager;
import io.undertow.server.session.Session;
import io.undertow.server.session.SessionAttachmentHandler;
import io.undertow.server.session.SessionConfig;
import io.undertow.server.session.SessionCookieConfig;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/** A small login application on Undertow's in-memory session manager, and a client for it. */
final class SessionServer implements AutoCloseable {
    final InMemorySessionManager manager;
    private final Undertow server;
    private final HttpClient client = HttpClient.newHttpClient();
    private final String base;

    SessionServer(InMemorySessionManager manager) {
        this.manager = manager;
        SessionCookieConfig cookies = new SessionCookieConfig();
        server = Undertow.builder().addHttpListener(0, "127.0.0.1")
                .setHandler(new SessionAttachmentHandler(this::handle, manager, cookies)).build();
        server.start();
        base = "http://127.0.0.1:" + ((InetSocketAddress) server.getListenerInfo().get(0).getAddress()).getPort();
    }

    private void handle(HttpServerExchange exchange) {
        if (exchange.isInIoThread()) {
            exchange.dispatch(this::handle);
            return;
        }
        SessionConfig config = exchange.getAttachment(SessionConfig.ATTACHMENT_KEY);
        String path = exchange.getRequestPath();
        Session session = manager.getSession(exchange, config);
        String answer = "anonymous";
        try {
            if (path.equals("/login")) {
                session = manager.createSession(exchange, config);
                session.setAttribute("user", exchange.getQueryParameters().get("user").getFirst());
                answer = "in";
            } else if (session != null) {
                switch (path) {
                    case "/logout" -> {
                        session.invalidate(exchange);
                        answer = "out";
                    }
                    case "/rotate" -> answer = session.changeSessionId(exchange, config) == null ? "refused" : "rotated";
                    case "/write" -> {
                        session.setAttribute("n", System.nanoTime());
                        answer = "written";
                    }
                    default -> answer = "user=" + session.getAttribute("user");
                }
            }
        } catch (IllegalStateException e) {
            answer = "gone";
        }
        exchange.getResponseSender().send(answer);
    }

    record Reply(String body, String cookie) {
    }

    Reply get(String path, String cookie) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
        if (cookie != null) request.header("Cookie", "JSESSIONID=" + cookie);
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        String set = response.headers().allValues("set-cookie").stream()
                .filter(c -> c.startsWith("JSESSIONID=")).reduce((a, b) -> b)
                .map(c -> c.substring(11, c.indexOf(';') < 0 ? c.length() : c.indexOf(';'))).orElse(null);
        return new Reply(response.body(), set == null || set.isEmpty() ? null : set);
    }

    @Override
    public void close() {
        server.stop();
        client.close();
    }
}
