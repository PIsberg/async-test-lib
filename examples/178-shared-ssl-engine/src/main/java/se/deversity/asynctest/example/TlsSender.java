package se.deversity.asynctest.example;

import java.nio.ByteBuffer;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;

/**
 * Encrypts messages and queues the records for the connection.
 *
 * <p>{@link #send} lets another thread queue its record between the call and the queue. {@link #sendInOrder} is the
 * fix: one lock around both. {@code onWrap} runs right before each call of {@code wrap}.
 */
public final class TlsSender {

    private final SSLEngine engine;
    private final Runnable onWrap;
    private final Queue<ByteBuffer> outbound = new ConcurrentLinkedQueue<>();

    public TlsSender(SSLEngine engine, Runnable onWrap) {
        this.engine = engine;
        this.onWrap = onWrap;
    }

    /** The bug: the records are queued in whichever order the threads get there. */
    public void send(ByteBuffer message) throws SSLException {
        outbound.add(wrapped(message));
    }

    /** The fix. */
    public void sendInOrder(ByteBuffer message) throws SSLException {
        synchronized (engine) {
            outbound.add(wrapped(message));
        }
    }

    public int queued() {
        return outbound.size();
    }

    private ByteBuffer wrapped(ByteBuffer message) throws SSLException {
        ByteBuffer record = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        onWrap.run();
        engine.wrap(message, record);
        return record.flip();
    }
}
