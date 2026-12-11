package com.example.regressions.milo;

// caught-by #1948: SPEC AsyncAssert.assertDeliveryRecovers

import com.example.regressions.usefulness.Usefulness;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncAssert;
import se.deversity.asynctest.LoopbackLink;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.regressions.milo.Runs.causeChain;
import static com.example.regressions.milo.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse Milo 1.1.8: after a short reconnect, the next notification of a quiet subscription
 * arrives 10 to 20 s late (async-findings report 91, #1948). The server keeps the Publish requests
 * of the dropped connection in the session's {@code PublishQueue} when {@code ActivateSession}
 * moves the session to the new secure channel, so the next event answers a request on the closed
 * channel. Each dead request in front of the live ones holds the event back by one keep-alive
 * period (10 s): the report measured 20,336 to 21,569 ms in 6 of 6 trials with two of them, and
 * three trials near 11 s it did not trace. This build measures about 10 s, which fits one dead
 * request; that was not traced either, and the test asserts only the delay, not how many.
 *
 * <p>The check is {@link AsyncAssert#assertDeliveryRecovers}: one event before a 300 ms cut of
 * every connection through a {@link LoopbackLink}, one 2 s after the client has reactivated its
 * session, each within 5 s. The twin cuts the same way, then opens a new session with its own
 * subscription; a new session's queue holds nothing from the old connection. Both check that the
 * cut closed the client's connection, so a client that bypassed the link fails instead of passing.
 */
class ReconnectDelayTest {

    private static final Duration BOUND = Duration.ofSeconds(5);

    private static Opc opc;
    private static final AtomicInteger RUNS = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        opc = new Opc();
    }

    @AfterAll
    static void stop() {
        opc.close();
    }

    private static void run(boolean freshSession) throws Throwable {
        Usefulness.run(config(1, 1).build(), () -> {
            String run = "r" + RUNS.incrementAndGet() + "-";
            try (LoopbackLink link = LoopbackLink.to(opc.port)) {
                AtomicReference<Subscriber> current = new AtomicReference<>(new Subscriber(opc.client(link.port())));
                try {
                    AsyncAssert.assertDeliveryRecovers("the event", BOUND, () -> {
                        Subscriber before = current.get();
                        before.expectReconnect();
                        if (link.cut(Duration.ofMillis(300)) == 0) {
                            throw new IllegalStateException("the cut closed no connection: the client is not connected through the link");
                        }
                        if (freshSession) {
                            before.disconnect();
                            current.set(new Subscriber(opc.client(link.port())));
                        } else {
                            before.awaitReconnected();
                        }
                        Thread.sleep(2_000);
                    }, phase -> {
                        String message = run + phase;
                        opc.fire(message);
                        Subscriber to = current.get();
                        return () -> to.received(message);
                    });
                } finally {
                    current.get().disconnect();
                }
            }
        });
    }

    @Test
    @Tag("async-finding-1948")
    void theFirstEventAfterAShortReconnectArrivesLate() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the event sent after the disruption arrived after ")
                && chain.contains(" ms, over the bound of 5000 ms; sent before the disruption it arrived after "), chain);
    }

    @Test
    void aNewSessionAfterTheCutGetsItsEventInTime() throws Throwable {
        run(true);
    }
}
