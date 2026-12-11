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

    @Test
    void aTimedCutRefusesConnectionsUntilItEnds() throws Exception {
        try (LoopbackLink link = LoopbackLink.to(echo.getLocalPort());
             Socket a = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
            assertEquals("a", roundTrip(a, "a"));
            Socket[] during = new Socket[1];
            Thread cutter = Thread.ofPlatform().start(() -> {
                try {
                    assertEquals(1, link.cut(Duration.ofMillis(800)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Thread.sleep(200);
            int serverSawBefore = accepted.get();
            during[0] = new Socket(InetAddress.getLoopbackAddress(), link.port());
            try (Socket refused = during[0]) {
                assertTrue(closedByPeer(refused), "a connection made during the cut was let through");
            }
            assertEquals(serverSawBefore, accepted.get(), "the server was reached while it was meant to be unreachable");
            cutter.join();
            assertTrue(closedByPeer(a), "a survived the cut");
            try (Socket after = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                assertEquals("after", roundTrip(after, "after"));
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
