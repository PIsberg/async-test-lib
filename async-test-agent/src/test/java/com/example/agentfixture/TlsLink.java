package com.example.agentfixture;

import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;

/** One end of a TLS connection (#2328): its records have to be sent in the order they were made in. */
public final class TlsLink {

    private final SSLEngine engine;
    private final Queue<ByteBuffer> outbound = new ConcurrentLinkedQueue<>();
    private final ReentrantLock sending = new ReentrantLock();
    private final AtomicInteger turns = new AtomicInteger();

    public TlsLink() {
        try {
            engine = SSLContext.getDefault().createSSLEngine();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        engine.setUseClientMode(true);
    }

    private ByteBuffer wrapped() throws SSLException {
        ByteBuffer record = ByteBuffer.allocate(20_000);
        engine.wrap(ByteBuffer.allocate(0), record);
        return record.flip();
    }

    /** The bug: another thread's record may reach the queue first. */
    public void send() throws SSLException {
        outbound.add(wrapped());
    }

    /** The bug in the other direction. */
    public void receive() throws SSLException {
        engine.unwrap(ByteBuffer.allocate(0), new ByteBuffer[] {ByteBuffer.allocate(20_000)});
    }

    /** One lock around the call and the queue. */
    public void sendInOrder() throws SSLException {
        sending.lock();
        try {
            outbound.add(wrapped());
        } finally {
            sending.unlock();
        }
    }

    /** Called by two threads at a time: one sends, and the other receives. */
    public void sendOrReceive() throws SSLException {
        if (turns.getAndIncrement() % 2 == 0) {
            send();
        } else {
            receive();
        }
    }

    /** Closes the engine beside whatever the others do, which its documentation allows. */
    public void closeBesideASender() throws SSLException {
        if (turns.getAndIncrement() % 2 == 0) {
            send();
        } else {
            engine.closeOutbound();
        }
    }
}
