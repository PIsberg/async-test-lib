package com.example.agentfixture;

/**
 * Apache CXF 4.2.4's {@code HttpClientBodyPublisher} shape (#1997): {@link #contentLength} tests a
 * plain field for null and then reads through it with no lock, while the synchronized
 * {@link #close} nulls it. A close between the test and the read makes the read throw
 * {@code NullPointerException}. The field is set only by the constructor, as CXF's is.
 */
public final class NullingStreamPublisher {

    /** What the publisher streams; only its length is read here. */
    static final class Stream {
        // Not final: a final long initialised with a constant is inlined, and nothing reads it.
        long contentLen = 42;
    }

    private Stream stream = new Stream();

    /** {@return the stream's length, or -1 once closed} Reads the field twice with no lock. */
    public long contentLength() {
        if (stream != null) {
            return stream.contentLen;
        }
        return -1;
    }

    /** Drops the stream, as CXF's close() and subscribe() do. */
    public synchronized void close() {
        stream = null;
    }

    /** The fix: the same two reads under the lock the close takes. */
    public static final class Locked {
        private Stream stream = new Stream();
        private int calls;

        /** {@return the stream's length, or -1 once closed} */
        public synchronized long contentLength() {
            if (stream != null) {
                return stream.contentLen;
            }
            return -1;
        }

        /** Drops the stream. */
        public synchronized void close() {
            stream = null;
        }

        /** An unlocked count both threads bump: reported, it shows this class is woven. */
        public void countACall() {
            calls++;
        }
    }

    /** The raced shape again, for reads handed to a pool by code the agent does not weave. */
    public static final class OnAPool {
        private Stream stream = new Stream();

        /** {@return the stream's length, or -1 once closed} Reads the field twice with no lock. */
        public long contentLength() {
            if (stream != null) {
                return stream.contentLen;
            }
            return -1;
        }

        /** Drops the stream. */
        public synchronized void close() {
            stream = null;
        }
    }
}
