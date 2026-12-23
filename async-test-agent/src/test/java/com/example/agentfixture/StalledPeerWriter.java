package com.example.agentfixture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritePendingException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Writes to an asynchronous socket whose peer never reads, recording nothing (#2190).
 *
 * <p>Once the socket buffers fill, a write stays pending until the channel closes, and an
 * {@code AsynchronousSocketChannel} allows one pending write at a time.
 * {@link #writeWithoutWaiting} submits from every caller and lets the JDK refuse the overlap,
 * which is the defect a heartbeat timer or a retry path writes. {@link #writeAndWait} writes a small
 * frame to a peer that drains it and waits for the write's future before the next caller may write,
 * which is the fix.
 */
public class StalledPeerWriter implements AutoCloseable {

    private static final int FLOOD = 16 * 1024 * 1024;

    private final ServerSocketChannel server;
    private final SocketChannel peer;
    private final AsynchronousSocketChannel channel;
    private final Object writers = new Object();

    /** Opens a loopback pair whose server end never reads. */
    public StalledPeerWriter() {
        try {
            server = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            channel = AsynchronousSocketChannel.open();
            channel.connect(server.getLocalAddress()).get(10, TimeUnit.SECONDS);
            peer = server.accept();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Submits a flood the peer never drains, without waiting: the defect. */
    public void writeWithoutWaiting() {
        try {
            channel.write(ByteBuffer.allocate(FLOOD));
        } catch (WritePendingException e) {
            // the overlap this fixture models; the detector reports it as it happens
        }
    }

    /**
     * Writes one small frame and waits for it, with nothing keeping another caller from writing
     * meanwhile: the writes rarely meet in a test, and throw when they do under load.
     *
     * @throws Exception if the write fails other than by meeting another
     */
    public void writeAndWaitUnguarded() throws Exception {
        // Staggered so that the writes do not meet: a sleep orders nothing, so nothing but luck
        // keeps one writer's frame from overlapping another's.
        Thread.sleep(40L * (Thread.currentThread().threadId() % 4));
        try {
            channel.write(ByteBuffer.wrap(new byte[] {1, 2, 3, 4})).get(10, TimeUnit.SECONDS);
        } catch (WritePendingException e) {
            // the writes met this time; the detector reports it either way
        }
    }

    /**
     * Writes one small frame and waits for it before the next caller writes: the fix.
     *
     * @throws Exception if the write fails
     */
    public void writeAndWait() throws Exception {
        synchronized (writers) {
            channel.write(ByteBuffer.wrap(new byte[] {1, 2, 3, 4})).get(10, TimeUnit.SECONDS);
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
        peer.close();
        server.close();
    }
}
