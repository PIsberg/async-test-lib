package se.deversity.asynctest.example.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A one-thread event loop that reads every channel it watches and counts the bytes.
 *
 * <p>{@link #direct} registers a channel from whichever thread calls {@link #watch}. The call
 * returns at once, but a {@code select} already in progress does not see the channel, so its
 * data waits for the loop's next timeout. {@link #queued} hands the registration to the loop
 * thread and wakes it, the reactor pattern. {@link Probe} is where a test watches the selector.
 */
public final class EventLoop implements AutoCloseable {

    /** How long one selection waits when nothing is ready, in milliseconds. */
    public static final long SELECT_TIMEOUT_MS = 500;

    /** Told at each selector call. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /** @param selector about to select */
        default void selecting(Selector selector) { }

        /** @param selector whose selected keys are about to be used */
        default void usingKeys(Selector selector) { }

        /** @param selector a channel was just registered with */
        default void registered(Selector selector) { }

        /** @param selector just woken */
        default void wokeUp(Selector selector) { }
    }

    private final Selector selector;
    private final boolean queued;
    private final Probe probe;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final AtomicLong bytesRead = new AtomicLong();
    private final Thread loop;
    private volatile boolean running = true;

    private EventLoop(boolean queued, Probe probe) {
        try {
            this.selector = Selector.open();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.queued = queued;
        this.probe = probe;
        this.loop = new Thread(this::run, "event-loop");
        this.loop.setDaemon(true);
        this.loop.start();
    }

    /**
     * @param probe where a test watches
     * @return a started loop that registers channels on the caller's thread
     */
    public static EventLoop direct(Probe probe) {
        return new EventLoop(false, probe);
    }

    /**
     * @param probe where a test watches
     * @return a started loop that registers channels on its own thread
     */
    public static EventLoop queued(Probe probe) {
        return new EventLoop(true, probe);
    }

    /** @return the bytes read from every watched channel so far */
    public long bytesRead() {
        return bytesRead.get();
    }

    /**
     * Starts reading {@code source}.
     *
     * @param source a pipe's source end
     */
    public void watch(Pipe.SourceChannel source) {
        Runnable register = () -> {
            try {
                source.configureBlocking(false);
                source.register(selector, SelectionKey.OP_READ);
                probe.registered(selector);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        if (queued) {
            tasks.add(register);
            selector.wakeup();
            probe.wokeUp(selector);
        } else {
            register.run();
        }
    }

    private void run() {
        ByteBuffer buffer = ByteBuffer.allocate(256);
        while (running) {
            try {
                probe.selecting(selector);
                selector.select(SELECT_TIMEOUT_MS);
                for (Runnable task; (task = tasks.poll()) != null; ) {
                    task.run();
                }
                probe.usingKeys(selector);
                for (Iterator<SelectionKey> it = selector.selectedKeys().iterator(); it.hasNext(); ) {
                    SelectionKey key = it.next();
                    it.remove();
                    buffer.clear();
                    int n = ((ReadableByteChannel) key.channel()).read(buffer);
                    if (n > 0) {
                        bytesRead.addAndGet(n);
                    } else if (n < 0) {
                        key.cancel();
                    }
                }
            } catch (IOException | RuntimeException e) {
                if (running) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    @Override
    public void close() {
        running = false;
        selector.wakeup();
        try {
            loop.join(5_000);
            selector.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
