package com.example.regressions.rsocket;

// caught-by #1953: SPEC AsyncAssert.assertDeliveryRecovers

import com.example.regressions.usefulness.Usefulness;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import se.deversity.asynctest.AsyncAssert;
import se.deversity.asynctest.LoopbackLink;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.ToIntFunction;

import static com.example.regressions.rsocket.Runs.causeChain;
import static com.example.regressions.rsocket.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RSocket-Java 1.1.5: a resume over a half-open connection stalls the session (#1953). When the path
 * dies, the client sees its connection end and resumes over a new one while the server still holds the
 * old one. {@code ServerRSocketSession.resumeWith} then waits for the old connection to close, which it
 * does not do itself, so no request is answered until the server's keepalive gives up on it, 90 s after
 * the last one here.
 *
 * <p>The check is {@link AsyncAssert#assertDeliveryRecovers} over {@link LoopbackLink#cutClientSide()}:
 * a request before the cut and one after it, each answered within 2 s. The twin cuts both sides of the
 * same connection, so the server knows at once and the session resumes. Both check that the cut met a
 * connection, so a client that bypassed the link fails instead of passing.
 */
class HalfOpenResumeTest {

    private static final Duration BOUND = Duration.ofSeconds(2);

    private static Resume resume() {
        return new Resume().sessionDuration(Duration.ofSeconds(120))
                .retry(Retry.fixedDelay(Long.MAX_VALUE, Duration.ofMillis(50)));
    }

    private static String text(Payload payload) {
        String text = payload.getDataUtf8();
        payload.release();
        return text;
    }

    private static void run(ToIntFunction<LoopbackLink> cut) throws Throwable {
        Usefulness.run(config(1, 1).build(), () -> {
            RSocket echo = new RSocket() {
                @Override
                public Mono<Payload> requestResponse(Payload payload) {
                    return Mono.just(DefaultPayload.create("re:" + text(payload)));
                }
            };
            CloseableChannel server = RSocketServer.create(SocketAcceptor.with(echo)).resume(resume())
                    .bind(TcpServerTransport.create("127.0.0.1", 0)).block(Duration.ofSeconds(20));
            try (LoopbackLink link = LoopbackLink.to(server.address().getPort())) {
                RSocket client = RSocketConnector.create().resume(resume())
                        .keepAlive(Duration.ofSeconds(20), Duration.ofSeconds(90))
                        .connect(TcpClientTransport.create("127.0.0.1", link.port())).block(Duration.ofSeconds(20));
                try {
                    AsyncAssert.assertDeliveryRecovers("the answer", BOUND, () -> {
                        if (cut.applyAsInt(link) == 0) {
                            throw new IllegalStateException("the cut met no connection: the client is not connected through the link");
                        }
                        Thread.sleep(500); // the client has resumed by now, unless the server keeps it waiting
                    }, phase -> {
                        CompletableFuture<String> answer = client.requestResponse(DefaultPayload.create("x" + phase))
                                .map(HalfOpenResumeTest::text).toFuture();
                        return () -> answer.isDone() && ("re:x" + phase).equals(answer.get());
                    });
                } finally {
                    client.dispose();
                }
            } finally {
                server.dispose();
            }
        });
    }

    @Test
    @Tag("async-finding-1953")
    void aRequestAfterAResumeOverAHalfOpenConnectionGetsNoAnswer() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(LoopbackLink::cutClientSide));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the answer sent after the disruption did not arrive within 20000 ms"), chain);
    }

    @Test
    void aRequestAfterACutBothSidesSawIsAnswered() throws Throwable {
        run(LoopbackLink::cut);
    }
}
