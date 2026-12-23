package se.deversity.asynctest;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A TCP forwarder on loopback that a test can cut, to see what a client and a server do across a
 * dropped connection (#1948).
 *
 * <p>Point the client at {@link #port()} instead of the server's port. Every connection made there
 * is forwarded to the target, and {@link #cut()} closes all of them at once, including one the
 * client has made but the link has not yet taken up; the client sees its connection end, with a
 * close or a reset rather than silence, and reconnects through the link. {@link #cut(Duration)}
 * also refuses new connections for a while: a client's connect still succeeds, and the connection
 * is closed at once, as by a server that is up but not serving. {@link #cutClientSide()} ends only
 * the client's side, as a dropped NAT entry or a dead network path does: the server keeps a
 * connection that says nothing more (#1953). Pair a cut with
 * {@link AsyncAssert#assertDeliveryRecovers} to fail a test whose deliveries come late after a
 * reconnect, and {@link #connections()} with {@link AsyncAssert#assertSettles} to fail one whose
 * client keeps reconnecting (#1951).
 *
 * <pre>{@code
 * try (LoopbackLink link = LoopbackLink.to(server.port())) {
 *     Client client = Client.connect("localhost", link.port());
 *     AsyncAssert.assertDeliveryRecovers("the event", Duration.ofSeconds(5),
 *             () -> { link.cut(Duration.ofMillis(300)); client.awaitReconnected(); },
 *             phase -> { server.fire("e" + phase); return () -> client.received("e" + phase); });
 * }
 * }</pre>
 *
 * <p>Each connection costs two platform daemon threads, one per direction, and its connection to
 * the target is given 10 s. When either side ends its stream, both sockets of that connection are
 * closed: a half-closed connection is not kept.
 *
 * @since 1.15.2
 */
@API(status = Status.EXPERIMENTAL, since = "1.15.2")
@SuppressFBWarnings(value = "UNENCRYPTED_SOCKET",
        justification = "a test forwarder that listens on loopback only and passes bytes through unchanged, so a TLS"
                + " connection made through it stays encrypted end to end")
public final class LoopbackLink implements AutoCloseable {

    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;

    private final InetSocketAddress target;
    private final ServerSocketChannel listen;
    private final Selector selector;
    private final int port;
    /** Taken up and cut under {@link #lock}, so a cut also sees what waits in the backlog. */
    private final Set<Connection> open = ConcurrentHashMap.newKeySet();
    private final Object lock = new Object();
    private final AtomicInteger numbered = new AtomicInteger();
    /** {@link System#nanoTime()} until which new connections are refused; guarded by {@link #lock}. */
    private long refusedUntil;
    private volatile boolean closed;

    /** One forwarded connection: the client's side, and the target's once connected. */
    private static final class Connection {
        final SocketChannel in;
        final int number;
        private @Nullable Socket out;
        private boolean ended;
        /** Whether only the target's side is left; its own end, a cut or a close ends it. */
        private volatile boolean abandoned;

        Connection(SocketChannel in, int number) {
            this.in = in;
            this.number = number;
        }

        /** Gives the connection its target side, or refuses when it has already been closed. */
        synchronized boolean attach(Socket target) {
            if (ended) {
                return false;
            }
            out = target;
            return true;
        }

        /** Closes the client's side alone; {@return whether it was still there} */
        boolean abandon() {
            synchronized (this) {
                if (ended || abandoned) {
                    return false;
                }
                abandoned = true;
            }
            closeQuietly(in);
            return true;
        }

        void close() {
            Socket target;
            synchronized (this) {
                ended = true;
                target = out;
            }
            closeQuietly(in);
            if (target != null) {
                closeQuietly(target);
            }
        }
    }

    private LoopbackLink(InetSocketAddress target) throws IOException {
        this.target = target;
        this.refusedUntil = System.nanoTime();
        this.listen = ServerSocketChannel.open();
        try {
            listen.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 50);
            listen.configureBlocking(false);
            this.selector = Selector.open();
            listen.register(selector, SelectionKey.OP_ACCEPT);
        } catch (IOException e) {
            closeQuietly(listen);
            throw e;
        }
        this.port = ((InetSocketAddress) listen.getLocalAddress()).getPort();
        Thread.ofPlatform().daemon().name("async-test-link-" + port).start(this::acceptLoop);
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
     * @param target the server's address, already resolved
     * @return a link accepting connections on {@link #port()}
     * @throws IllegalArgumentException if {@code target} is null or unresolved
     * @throws IOException              if no local port can be bound
     */
    public static LoopbackLink to(InetSocketAddress target) throws IOException {
        if (target == null || target.isUnresolved()) {
            throw new IllegalArgumentException("target must be a resolved address, was " + target);
        }
        return new LoopbackLink(target);
    }

    /**
     * The loopback port a client connects to instead of the server's.
     *
     * @return the port, chosen by the operating system when the link started
     */
    public int port() {
        return port;
    }

    /**
     * Closes every connection made through the link, including one still waiting to be taken up.
     * New connections are accepted again at once.
     *
     * @return how many client connections were closed
     */
    public int cut() {
        synchronized (lock) {
            return cutLocked();
        }
    }

    /**
     * Closes the client's side of every connection and leaves the server's side open and silent, the
     * half-open connection a server is left with when the path to its client dies (#1953). What the
     * server still sends on it is read and dropped. It ends when the server closes it, or with the
     * next {@link #cut()} or {@link #close()}. New connections are accepted at once, unless a
     * {@link #cut(Duration)} still refuses them, so a client that reconnects meets a server that still
     * believes in the old connection.
     *
     * @return how many client connections were closed
     * @since 1.17.0
     */
    public int cutClientSide() {
        synchronized (lock) {
            // One the client has made already is part of the outage; inside a refusal it is closed in full.
            int cut = takeUp(System.nanoTime() - refusedUntil < 0);
            for (Connection connection : open) {
                if (connection.abandon()) {
                    cut++;
                }
            }
            return cut;
        }
    }

    /**
     * How many connections the link has accepted for forwarding since it started, whether or not the
     * target answered; those a {@link #cut(Duration)} refused are not counted. One more for every
     * reconnect. Give it to {@link AsyncAssert#assertSettles} to fail a client that
     * keeps reconnecting.
     *
     * @return the count so far
     * @since 1.17.0
     */
    public int connections() {
        return numbered.get();
    }

    /**
     * Closes every connection and refuses new ones for {@code refusedFor}: a connection made
     * meanwhile is accepted and closed at once. Returns when the window has ended. Windows that
     * overlap end with the last of them.
     *
     * @param refusedFor how long the server stays unreachable
     * @return how many client connections were closed when the window opened
     * @throws IllegalArgumentException if {@code refusedFor} is null or negative
     * @throws InterruptedException     if the calling thread is interrupted while it waits; the
     *                                  window still ends when it was due to
     */
    public int cut(Duration refusedFor) throws InterruptedException {
        if (refusedFor == null || refusedFor.isNegative()) {
            throw new IllegalArgumentException("refusedFor must be zero or positive, was " + refusedFor);
        }
        int cut;
        synchronized (lock) {
            long until = System.nanoTime() + refusedFor.toNanos();
            if (until - refusedUntil > 0) {
                refusedUntil = until;
            }
            cut = cutLocked();
        }
        Thread.sleep(refusedFor);
        return cut;
    }

    /** Stops accepting and closes every connection made through the link. */
    @Override
    public void close() {
        closed = true;
        synchronized (lock) {
            cutLocked();
            closeQuietly(listen);
        }
        closeQuietly(selector);
    }

    // open is a ConcurrentHashMap key set, whose iterator tolerates removal, and remove() returning
    // true decides whether this call closes and counts a connection another cut may also be taking.
    @SuppressWarnings("ModifyCollectionInEnhancedForLoop")
    private int cutLocked() {
        int cut = takeUp(true);
        for (Connection connection : open) {
            if (open.remove(connection)) {
                boolean hadClient = !connection.abandoned;
                connection.close();
                if (hadClient) {
                    cut++;
                }
            }
        }
        return cut;
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                selector.select();
                selector.selectedKeys().clear();
            } catch (ClosedSelectorException e) {
                return;
            } catch (IOException e) {
                pause();
                continue;
            }
            synchronized (lock) {
                takeUp(closed || System.nanoTime() - refusedUntil < 0);
            }
        }
    }

    /**
     * Takes up every connection waiting in the backlog, closing each when {@code refuse} is set and
     * forwarding it otherwise. Called with {@link #lock} held.
     *
     * @return how many were closed
     */
    private int takeUp(boolean refuse) {
        int closedHere = 0;
        while (true) {
            SocketChannel in;
            try {
                in = listen.accept();
            } catch (IOException e) {
                return closedHere;
            }
            if (in == null) {
                return closedHere;
            }
            if (refuse) {
                closeQuietly(in);
                closedHere++;
                continue;
            }
            Connection connection = new Connection(in, numbered.incrementAndGet());
            open.add(connection);
            Thread.ofPlatform().daemon().name(name(connection, "up")).start(() -> forward(connection));
        }
    }

    private void forward(Connection connection) {
        Socket out = new Socket();
        try {
            out.connect(target, CONNECT_TIMEOUT_MILLIS);
        } catch (IOException | RuntimeException unreachable) {
            closeQuietly(out);
            open.remove(connection);
            connection.close();
            return;
        }
        if (!connection.attach(out)) {
            closeQuietly(out);
            return;
        }
        try {
            Thread.ofPlatform().daemon().name(name(connection, "down"))
                    .start(() -> down(connection, out));
        } catch (RuntimeException | OutOfMemoryError noThread) {
            open.remove(connection);
            connection.close();
            return;
        }
        pump(() -> connection.in.socket().getInputStream().transferTo(out.getOutputStream()));
        if (!connection.abandoned) {
            end(connection);
        }
    }

    /** What the target sends, to the client while it is there; an abandoned connection ends here. */
    private void down(Connection connection, Socket out) {
        pump(() -> out.getInputStream().transferTo(connection.in.socket().getOutputStream()));
        if (connection.abandoned) {
            pump(() -> out.getInputStream().transferTo(OutputStream.nullOutputStream()));
        }
        end(connection);
    }

    private void end(Connection connection) {
        open.remove(connection);
        connection.close();
    }

    /** One direction of a connection, until either side ends it. */
    @FunctionalInterface
    private interface Transfer {
        void run() throws IOException;
    }

    private static void pump(Transfer transfer) {
        try {
            transfer.run();
        } catch (IOException ignored) {
            // a cut, or either side going away
        }
    }

    private String name(Connection connection, String direction) {
        return "async-test-link-" + port + "-" + connection.number + "-" + direction;
    }

    /** Backs off after an accept failure that did not close the link, such as running out of descriptors. */
    private static void pause() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
