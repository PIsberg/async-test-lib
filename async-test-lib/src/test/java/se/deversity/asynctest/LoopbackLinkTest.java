package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The loopback forwarder a test cuts to disrupt a connection (#1948). */
class LoopbackLinkTest {

    private ServerSocket echo;
    private final java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach
    void startEcho() throws IOException {
        echo = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().start(() -> {
            while (!echo.isClosed()) {
                try {
                    Socket s = echo.accept();
                    accepted.incrementAndGet();
                    Thread.ofPlatform().daemon().start(() -> {
                        try (s) {
                            s.getInputStream().transferTo(s.getOutputStream());
                        } catch (IOException ignored) {
                            // the peer went away
                        }
                    });
                } catch (IOException ignored) {
                    // closed
                }
            }
        });
    }

    @AfterEach
    void stopEcho() throws IOException {
        echo.close();
    }

    private static String roundTrip(Socket s, String text) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
        byte[] back = new byte[text.length()];
        InputStream in = s.getInputStream();
        int read = 0;
        while (read < back.length) {
            int n = in.read(back, read, back.length - read);
            if (n < 0) {
                throw new SocketException("closed after " + read + " bytes");
            }
            read += n;
        }
        return new String(back, StandardCharsets.UTF_8);
    }

    /** True when the connection is gone: a read ends or fails within two seconds. */
    private static boolean closedByPeer(Socket s) throws IOException {
        s.setSoTimeout(2_000);
        try {
            return s.getInputStream().read() < 0;
        } catch (java.net.SocketTimeoutException alive) {
            return false;
        } catch (SocketException e) {
            return true;
        }
    }

    @Test
    void forwardsBothWays() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort());
             Socket s = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
            assertEquals("hello", roundTrip(s, "hello"));
            assertEquals("again", roundTrip(s, "again"));
        }
    }

    @Test
    void cutClosesEveryOpenConnectionAndCountsThem() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort());
             Socket a = new Socket(InetAddress.getLoopbackAddress(), link.port());
             Socket b = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
            assertEquals("a", roundTrip(a, "a"));
            assertEquals("b", roundTrip(b, "b"));
            assertEquals(2, link.cut());
            assertTrue(closedByPeer(a), "a survived the cut");
            assertTrue(closedByPeer(b), "b survived the cut");
            try (Socket c = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertEquals("c", roundTrip(c, "c"), "a plain cut refuses nothing afterwards");
            }
        }
    }

    /** Waits until {@code cutter} sleeps in its {@code cut(Duration)}: the window is open from then on (a fixed wait lost). */
    private static void awaitWindow(Thread cutter) throws InterruptedException {
        while (cutter.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(cutter.isAlive(), "the cut ended before it was seen to begin");
            Thread.sleep(1);
        }
    }

    @Test
    void aTimedCutRefusesConnectionsUntilItEnds() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort());
             Socket a = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
            assertEquals("a", roundTrip(a, "a"));
            Socket[] during = new Socket[1];
            java.util.concurrent.atomic.AtomicInteger counted = new java.util.concurrent.atomic.AtomicInteger(-1);
            Thread cutter = Thread.ofPlatform().start(() -> {
                try {
                    counted.set(link.cut(Duration.ofMillis(1_500)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitWindow(cutter);
            int serverSawBefore = accepted.get();
            during[0] = new Socket(InetAddress.getLoopbackAddress(), link.port());
            try (Socket refused = during[0]) {
                assertTrue(closedByPeer(refused), "a connection made during the cut was let through");
            }
            assertEquals(serverSawBefore, accepted.get(), "the server was reached while it was meant to be unreachable");
            cutter.join();
            assertEquals(1, counted.get(), "the timed cut counted the wrong number of connections");
            assertTrue(closedByPeer(a), "a survived the cut");
            try (Socket after = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertEquals("after", roundTrip(after, "after"));
            }
        }
    }

    @Test
    void aClientSideCutLeavesTheServerItsConnection() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
             LoopbackLink link = LoopbackLink.to(silent.getLocalPort());
             Socket client = new Socket(InetAddress.getLoopbackAddress(), link.port());
             Socket server = silent.accept()) {
            client.getOutputStream().write('x');
            assertEquals('x', server.getInputStream().read());

            assertEquals(1, link.cutClientSide());

            assertTrue(closedByPeer(client), "the client kept its connection");
            assertFalse(closedByPeer(server), "the server was told");
            for (int i = 0; i < 100; i++) { // what the server still sends goes nowhere, without an error
                server.getOutputStream().write(new byte[1024]);
            }
            assertFalse(closedByPeer(server), "sending into the dead connection ended it");
            try (Socket again = new Socket(InetAddress.getLoopbackAddress(), link.port());
                 Socket fresh = silent.accept()) {
                again.getOutputStream().write('y');
                assertEquals('y', fresh.getInputStream().read(), "new connections work");
                assertEquals(1, link.cut(), "the abandoned connection has no client side left to count");
            }
            assertTrue(closedByPeer(server), "a full cut ends the abandoned side too");
        }
    }

    @Test
    void anAbandonedConnectionEndsWithItsServer() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
             LoopbackLink link = LoopbackLink.to(silent.getLocalPort());
             Socket client = new Socket(InetAddress.getLoopbackAddress(), link.port());
             Socket server = silent.accept()) {
            assertEquals(1, link.cutClientSide());
            assertTrue(closedByPeer(client));
            assertFalse(closedByPeer(server));

            server.shutdownOutput(); // the server gives up on it, and can still see the link close its end

            assertTrue(closedByPeer(server), "the link kept a connection both sides have left");
        }
    }

    @Test
    void aClientSideCutDuringARefusalForwardsNothing() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort())) {
            Thread cutter = Thread.ofPlatform().start(() -> {
                try {
                    link.cut(Duration.ofMillis(1_500));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitWindow(cutter);
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                link.cutClientSide(); // it or the accepting thread refuses this one
                assertTrue(closedByPeer(s));
            }
            assertEquals(0, link.connections(), "refused, not forwarded");
            cutter.join();
        }
    }

    @Test
    void anAbandonedConnectionEndsWithTheLink() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Socket server;
            try (LoopbackLink link = LoopbackLink.to(silent.getLocalPort());
                 Socket client = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                server = silent.accept();
                assertEquals(1, link.cutClientSide());
                assertEquals(0, link.cutClientSide(), "it is abandoned already");
                assertTrue(closedByPeer(client));
            }
            try (server) {
                assertTrue(closedByPeer(server), "closing the link left the server's side open");
            }
        }
    }

    @Test
    void connectionsTakenUpAreCounted() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort())) {
            assertEquals(0, link.connections());
            for (int i = 1; i <= 3; i++) {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                    assertEquals("a", roundTrip(s, "a"));
                    assertEquals(i, link.connections());
                }
            }
        }
    }

    @Test
    void closeStopsAcceptingAndCutsWhatIsOpen() throws Exception {
        LoopbackLink link = LoopbackLink.to(echo.getLocalPort());
        int port = link.port();
        try (Socket a = new Socket(InetAddress.getLoopbackAddress(), port)) {
            assertEquals("a", roundTrip(a, "a"));
            link.close();
            assertTrue(closedByPeer(a), "a survived close");
            assertThrows(IOException.class, () -> {
                try (Socket late = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    roundTrip(late, "late");
                }
            });
        }
    }

    @Test
    void aConnectionNotYetAcceptedIsCutToo() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort())) {
            for (int i = 0; i < 50; i++) {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                    int cut = link.cut();
                    assertEquals(1, cut, "try " + i + ": a connection made just before the cut was not counted");
                    assertTrue(closedByPeer(s), "try " + i + ": a connection made just before the cut survived it");
                }
            }
        }
    }

    @Test
    void anOverlappingShorterCutDoesNotEndALongerWindow() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort())) {
            Thread longCut = Thread.ofPlatform().start(() -> {
                try {
                    link.cut(Duration.ofMillis(2_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitWindow(longCut);
            link.cut(Duration.ofMillis(100));
            Thread.sleep(200);
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertTrue(closedByPeer(s), "the short cut ended the long one's window");
            }
            longCut.join();
            try (Socket after = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertEquals("after", roundTrip(after, "after"));
            }
        }
    }

    @Test
    void badArgumentsAreRefused() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> LoopbackLink.to(null));
        assertThrows(IllegalArgumentException.class,
                () -> LoopbackLink.to(java.net.InetSocketAddress.createUnresolved("nowhere.invalid", 80)));
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort())) {
            assertThrows(IllegalArgumentException.class, () -> link.cut(null));
            assertThrows(IllegalArgumentException.class, () -> link.cut(Duration.ofMillis(-1)));
        }
    }

    @Test
    void anInterruptedTimedCutThrowsAndItsWindowStillEndsOnTime() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort())) {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> link.cut(Duration.ofMillis(500)));
            assertTrue(!Thread.currentThread().isInterrupted(), "InterruptedException leaves the flag clear");
            try (Socket during = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertTrue(closedByPeer(during), "the window ended with the interrupt");
            }
            Thread.sleep(700);
            try (Socket after = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertEquals("after", roundTrip(after, "after"));
            }
        }
    }

    @Test
    void aTargetNobodyListensOnClosesTheIncomingConnection() throws Exception {
        int dead;
        try (ServerSocket gone = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            dead = gone.getLocalPort();
        }
        try (LoopbackLink link = LoopbackLink.to(dead);
             Socket s = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
            assertTrue(closedByPeer(s));
        }
    }
}
