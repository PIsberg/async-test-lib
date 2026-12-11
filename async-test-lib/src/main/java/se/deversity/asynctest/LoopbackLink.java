package se.deversity.asynctest;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A TCP forwarder on loopback that a test can cut, to see what a client and a server do across a
 * dropped connection (#1948).
 *
 * <p>Point the client at {@link #port()} instead of the server's port. Every connection made there
 * is forwarded to the target, and {@link #cut()} closes all of them at once, as a network that
 * drops them would; the client sees its connection end and reconnects through the link.
 * {@link #cut(Duration)} also refuses new connections for a while, as a server that is briefly
 * unreachable would. Pair it with {@link AsyncAssert#assertDeliveryRecovers} to fail a test whose
 * deliveries come late after a reconnect.
 *
 * <pre>{@code
 * try (LoopbackLink link = LoopbackLink.to(server.port())) {
 *     Client client = Client.connect("localhost", link.port());
 *     AsyncAssert.assertDeliveryRecovers("the event", Duration.ofSeconds(5),
 *             () -> { link.cut(Duration.ofMillis(300)); client.awaitReconnected(); },
 *             attempt -> { server.fire("e" + attempt); return () -> client.received("e" + attempt); });
 * }
 * }</pre>
 *
 * <p>Each connection costs two platform daemon threads, one per direction. When either side ends
 * its stream, both sockets of that connection are closed: a half-closed connection is not kept.
 *
 * @since 1.15.2
 */
@API(status = Status.EXPERIMENTAL, since = "1.15.2")
@SuppressFBWarnings(value = {"UNENCRYPTED_SERVER_SOCKET", "UNENCRYPTED_SOCKET"},
        justification = "a test forwarder that listens on loopback only and passes bytes through unchanged, so a TLS"
                + " connection made through it stays encrypted end to end")
public final class LoopbackLink implements AutoCloseable {

    private final ServerSocket listen;
    private final InetSocketAddress target;
    private final Set<Connection> open = ConcurrentHashMap.newKeySet();
    private volatile boolean refusing;

    /** Both sockets of one forwarded connection. */
    private record Connection(Socket in, Socket out) {
        void close() {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private LoopbackLink(InetSocketAddress target) throws IOException {
        this.target = target;
        this.listen = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().name("async-test-link-" + listen.getLocalPort()).start(this::accept);
    }

    /**
     * Starts a link to a server listening on loopback.
     *
     * @param targetPort the server's port on the loopback address
     * @return a link accepting connections on {@link #port()}
     * @throws IOException if no local port can be bound
     */
    public static LoopbackLink to(int targetPort) throws IOException {
        return to(new InetSocketAddress(InetAddress.getLoopbackAddress(), targetPort));
    }

    /**
     * Starts a link to a server at any address; the link itself listens on loopback only.
     *
     * @param target the server's address
     * @return a link accepting connections on {@link #port()}
     * @throws IOException if no local port can be bound
     */
    public static LoopbackLink to(InetSocketAddress target) throws IOException {
        if (target == null) {
            throw new IllegalArgumentException("target must not be null");
        }
        return new LoopbackLink(target);
    }

    /**
     * The loopback port a client connects to instead of the server's.
     *
     * @return the port, chosen by the operating system when the link started
     */
    public int port() {
        return listen.getLocalPort();
    }

    /**
     * Closes every connection open through the link. New connections are accepted again at once.
     *
     * @return how many client connections were closed
     */
    public int cut() {
        int cut = 0;
        for (Connection connection : open) {
            if (open.remove(connection)) {
                connection.close();
                cut++;
            }
        }
        return cut;
    }

    /**
     * Closes every open connection and refuses new ones for {@code refusedFor}: a connection made
     * meanwhile is accepted and closed at once. Returns when the window has ended.
     *
     * @param refusedFor how long the server stays unreachable
     * @return how many client connections were closed when the window opened
     * @throws InterruptedException if the calling thread is interrupted during the window, which
     *                              then ends early
     */
    public int cut(Duration refusedFor) throws InterruptedException {
        if (refusedFor == null || refusedFor.isNegative()) {
            throw new IllegalArgumentException("refusedFor must be zero or positive, was " + refusedFor);
        }
        refusing = true;
        try {
            int cut = cut();
            Thread.sleep(refusedFor);
            return cut;
        } finally {
            refusing = false;
        }
    }

    /** Stops accepting and closes every open connection. */
    @Override
    public void close() {
        closeQuietly(listen);
        cut();
    }

    private void accept() {
        while (!listen.isClosed()) {
            Socket in;
            try {
                in = listen.accept();
            } catch (IOException closed) {
                continue; // the loop ends once the listener is closed
            }
            if (refusing) {
                closeQuietly(in);
                continue;
            }
            Socket out;
            try {
                out = new Socket(target.getAddress(), target.getPort());
            } catch (IOException unreachable) {
                closeQuietly(in);
                continue;
            }
            Connection connection = new Connection(in, out);
            open.add(connection);
            // a cut that began after the check above has already walked the set
            if (refusing || listen.isClosed()) {
                open.remove(connection);
                connection.close();
                continue;
            }
            pump(connection, in, out, "up");
            pump(connection, out, in, "down");
        }
    }

    private void pump(Connection connection, Socket from, Socket to, String direction) {
        Thread.ofPlatform().daemon().name("async-test-link-" + port() + "-" + direction).start(() -> {
            try {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException ignored) {
                // a cut, or either side going away
            } finally {
                open.remove(connection);
                connection.close();
            }
        });
    }

    @SuppressFBWarnings(value = "DE_MIGHT_IGNORE",
            justification = "closing a socket that a cut or the peer may already have closed; nothing to report")
    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // already closed
        }
    }
}
