package com.example;

import io.rsocket.ConnectionSetupPayload;
import io.rsocket.Payload;
import io.rsocket.RSocket;
import io.rsocket.SocketAcceptor;
import io.rsocket.core.RSocketConnector;
import io.rsocket.core.RSocketServer;
import io.rsocket.core.Resume;
import io.rsocket.transport.netty.client.TcpClientTransport;
import io.rsocket.transport.netty.server.CloseableChannel;
import io.rsocket.transport.netty.server.TcpServerTransport;
import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/** A resumable RSocket server and client on loopback, with a forwarder between them that can cut the connection. */
public final class Echo implements AutoCloseable {
    public final Map<String, Integer> fired = new ConcurrentHashMap<>();
    public final CloseableChannel server;
    public final Proxy proxy;
    public final HalfProxy half;
    public final RSocket client;

    public static Resume resume() {
        Resume resume = new Resume().sessionDuration(Duration.ofSeconds(Integer.getInteger("session", 120)))
                .retry(Retry.fixedDelay(Long.MAX_VALUE, Duration.ofMillis(Integer.getInteger("retry", 50))));
        if (Boolean.getBoolean("cleanup")) resume.cleanupStoreOnKeepAlive();
        return resume;
    }

    public Echo() throws Exception {
        RSocket handler = new RSocket() {
            @Override
            public Mono<Void> fireAndForget(Payload p) {
                fired.merge(text(p), 1, Integer::sum);
                return Mono.empty();
            }

            @Override
            public Mono<Payload> requestResponse(Payload p) {
                String text = text(p);
                return Mono.delay(Duration.ofMillis(5)).map(t -> DefaultPayload.create("re:" + text));
            }

            @Override
            public Flux<Payload> requestStream(Payload p) {
                int n = Integer.parseInt(text(p));
                return numbers(n);
            }

            @Override
            public Flux<Payload> requestChannel(Publisher<Payload> in) {
                return Flux.from(in).map(p -> DefaultPayload.create(text(p)));
            }
        };
        server = RSocketServer.create(SocketAcceptor.with(handler)).resume(resume())
                .bind(TcpServerTransport.create("127.0.0.1", 0)).block(Duration.ofSeconds(10));
        proxy = new Proxy(server.address().getPort());
        half = new HalfProxy(server.address().getPort());
        client = RSocketConnector.create().resume(resume())
                .keepAlive(Duration.ofMillis(Integer.getInteger("keepalive", 20_000)), Duration.ofMillis(Integer.getInteger("lifetime", 90_000)))
                .connect(TcpClientTransport.create("127.0.0.1", Boolean.getBoolean("half") ? half.port() : proxy.port())).block(Duration.ofSeconds(10));
    }

    /** 0..n-1, one every {@code -Dinterval} ms (0: as fast as they are asked for), padded to {@code -Dsize} bytes. */
    public static Flux<Payload> numbers(int n) {
        int interval = Integer.getInteger("interval", 2);
        String padding = " ".repeat(Integer.getInteger("size", 0));
        Flux<Long> source = interval == 0 ? Flux.range(0, n).map(Integer::longValue)
                : Flux.interval(Duration.ofMillis(interval)).onBackpressureBuffer().take(n);
        return source.map(i -> DefaultPayload.create(i + padding));
    }

    /** Reads the payload and gives it back to the allocator. */
    public static String text(Payload p) {
        String text = p.getDataUtf8().trim();
        p.release();
        return text;
    }

    @Override
    public void close() throws Exception {
        client.dispose();
        server.dispose();
        proxy.close();
        half.close();
    }
}
