package com.example;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** A TCP forwarder on loopback whose open connections can all be cut at once. */
public final class Proxy implements AutoCloseable {
    private final ServerSocket listen;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    public volatile boolean down;
    /** Where new connections are forwarded to. */
    public volatile int target;

    public Proxy(int target) throws IOException {
        this.target = target;
        listen = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().start(() -> {
            while (!listen.isClosed()) {
                try {
                    Socket in = listen.accept();
                    if (down) {
                        in.close();
                        continue;
                    }
                    Socket out = new Socket(InetAddress.getLoopbackAddress(), this.target);
                    open.add(in);
                    open.add(out);
                    pump(in, out);
                    pump(out, in);
                } catch (IOException ignored) {
                }
            }
        });
    }

    public int port() {
        return listen.getLocalPort();
    }

    private void pump(Socket from, Socket to) {
        Thread.ofPlatform().daemon().start(() -> {
            try (from; to) {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException ignored) {
            } finally {
                open.remove(from);
                open.remove(to);
            }
        });
    }

    public void cut() {
        for (Socket s : open) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void close() throws IOException {
        listen.close();
        cut();
    }
}
