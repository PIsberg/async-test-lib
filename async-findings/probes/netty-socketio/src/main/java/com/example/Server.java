package com.example;

import com.corundumstudio.socketio.Configuration;
import com.corundumstudio.socketio.SocketIOServer;
import io.socket.client.IO;
import io.socket.client.Socket;
import java.net.ServerSocket;
import java.net.URI;
import java.util.concurrent.*;

/** A netty-socketio server on a free loopback port, and real socket.io-client-java clients for it. */
public final class Server implements AutoCloseable {
    public final SocketIOServer io;
    public final int port;

    public Server(java.util.function.Consumer<SocketIOServer> listeners) throws Exception {
        try (var s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        var configuration = new Configuration();
        configuration.setHostname("127.0.0.1");
        configuration.setPort(port);
        io = new SocketIOServer(configuration);
        listeners.accept(io);
        io.start();
    }

    /** A connected client. {@code transports} empty: the client default, long polling first and then an upgrade. */
    public Socket connect(java.util.function.Consumer<Socket> listeners, String... transports) throws Exception {
        var options = new IO.Options();
        options.forceNew = true;
        options.reconnection = false;
        if (transports.length > 0) options.transports = transports;
        if (Boolean.getBoolean("ownHttp")) {
            // an OkHttp client per socket, so requests an earlier socket left open cannot take this one's slots
            var http = new okhttp3.OkHttpClient.Builder().readTimeout(java.time.Duration.ofMinutes(2)).build();
            options.callFactory = http;
            options.webSocketFactory = http;
        }
        Socket socket = IO.socket(URI.create("http://127.0.0.1:" + port), options);
        listeners.accept(socket);
        var connected = new CountDownLatch(1);
        socket.once(Socket.EVENT_CONNECT, a -> connected.countDown());
        socket.connect();
        if (!connected.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("not connected");
        return socket;
    }

    @Override
    public void close() {
        io.stop();
    }
}
