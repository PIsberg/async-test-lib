package se.deversity.asynctest.example.service;

import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.WritePendingException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Sends whole messages over an {@link AsynchronousSocketChannel} shared by request threads.
 *
 * <p>A socket channel allows one pending write. {@link #retrying} lets every thread write and spins
 * on {@code WritePendingException} until its turn comes: the messages arrive, the collisions are
 * hidden, and every caller burns CPU waiting. {@link #serialized} holds one lock from a message's
 * first write to its last completion, so a write never meets another. {@link Probe} is where a test
 * watches each write.
 */
public final class Connection {

    /** Told around each write. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * A write of {@code buf} is about to be submitted.
         *
         * @param channel the channel
         * @param buf     the buffer
         */
        default void writing(AsynchronousSocketChannel channel, ByteBuffer buf) { }

        /**
         * The write of {@code buf} completed.
         *
         * @param channel the channel
         * @param buf     the buffer
         */
        default void written(AsynchronousSocketChannel channel, ByteBuffer buf) { }
    }

    private final AsynchronousSocketChannel channel;
    private final ReentrantLock sendLock;
    private final Probe probe;

    private Connection(AsynchronousSocketChannel channel, boolean serialized, Probe probe) {
        this.channel = channel;
        this.sendLock = serialized ? new ReentrantLock() : null;
        this.probe = probe;
    }

    /**
     * @param channel the connected channel
     * @param probe   where a test watches
     * @return a connection whose senders retry on WritePendingException
     */
    public static Connection retrying(AsynchronousSocketChannel channel, Probe probe) {
        return new Connection(channel, false, probe);
    }

    /**
     * @param channel the connected channel
     * @param probe   where a test watches
     * @return a connection that lets one message be written at a time
     */
    public static Connection serialized(AsynchronousSocketChannel channel, Probe probe) {
        return new Connection(channel, true, probe);
    }

    /**
     * Writes all of {@code message}, waiting for each write to complete.
     *
     * @param message the bytes to send
     */
    public void send(byte[] message) {
        if (sendLock != null) {
            sendLock.lock();
        }
        try {
            ByteBuffer buf = ByteBuffer.wrap(message);
            while (buf.hasRemaining()) {
                probe.writing(channel, buf);
                Future<Integer> write;
                try {
                    write = channel.write(buf);
                } catch (WritePendingException busy) {
                    Thread.onSpinWait();               // another thread's write is pending: try again
                    continue;
                }
                write.get(30, TimeUnit.SECONDS);
                probe.written(channel, buf);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException(e);
        } finally {
            if (sendLock != null) {
                sendLock.unlock();
            }
        }
    }
}
