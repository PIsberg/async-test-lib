package com.example;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * A TCP forwarder that can lose a connection on one side only, as a dropped NAT entry or a dead network path does: the
 * client's socket closes, the server's stays open and silent until {@link #release()}.
 */
public final class HalfProxy implements AutoCloseable {
    private static final class Pair {
        final Socket in, out;
        volatile boolean abandoned;

        Pair(Socket in, Socket out) {
            this.in = in;
            this.out = out;
        }
    }

    private final ServerSocket listen;
    private final Queue<Pair> live = new ConcurrentLinkedQueue<>(), lost = new ConcurrentLinkedQueue<>();

    public HalfProxy(int target) throws IOException {
        listen = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        daemon(() -> {
            while (!listen.isClosed()) {
                try {
                    Socket in = listen.accept();
                    Pair pair = new Pair(in, new Socket(InetAddress.getLoopbackAddress(), target));
                    live.add(pair);
                    daemon(() -> pump(pair, pair.in, pair.out, false));
                    daemon(() -> pump(pair, pair.out, pair.in, true));
                } catch (IOException ignored) {
                }
            }
        });
    }

    public int port() {
        return listen.getLocalPort();
    }

    private static void daemon(Runnable task) {
        Thread.ofPlatform().daemon().start(task);
    }

    private static void pump(Pair pair, Socket from, Socket to, boolean toClient) {
        byte[] buffer = new byte[8192];
        try {
            for (int n; (n = from.getInputStream().read(buffer)) >= 0; ) {
                if (pair.abandoned) continue;
                try {
                    to.getOutputStream().write(buffer, 0, n);
                } catch (IOException e) {
                    if (!pair.abandoned) throw e;
                }
            }
        } catch (IOException ignored) {
        }
        if (!pair.abandoned) {
            close(pair.in);
            close(pair.out);
        }
    }

    private static void close(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    /** Closes the client side of every connection and leaves the server side open. */
    public void abandon() {
        for (Pair p; (p = live.poll()) != null; ) {
            p.abandoned = true;
            lost.add(p);
            close(p.in);
        }
    }

    /** Closes the server side of the abandoned connections, as the server's own network stack eventually does. */
    public int release() {
        int n = 0;
        for (Pair p; (p = lost.poll()) != null; n++) close(p.out);
        return n;
    }

    @Override
    public void close() throws IOException {
        listen.close();
        abandon();
        release();
    }
}
