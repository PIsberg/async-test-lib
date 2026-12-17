package com.example.agentfixture;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * {@link ReturnedConnectionReader} with the connection's state reached only through its accessors,
 * which is all the agent's default mode weaves (#2201). Records nothing: the woven
 * {@code borrowObject} and {@code returnObject} and the woven getter and setter are the only feed.
 *
 * <p>The pool resets each connection through its setter as it comes back, inside
 * {@code returnObject} on the returning thread, as a factory's {@code passivateObject} does: that
 * write is the pool's, and must not read as the caller's.
 */
public final class ReturnedAccessorReader {

    /** A pooled connection whose one piece of state is read and written through accessors only. */
    public static class Conn {
        private int rows;

        public int getRows() {
            return rows;
        }

        public void setRows(int rows) {
            this.rows = rows;
        }
    }

    /**
     * The connection of a reader that runs the fix: a class of its own, so a finding names which of
     * two readers in one run it came from.
     */
    public static final class SparedConn extends Conn {
    }

    private final GenericObjectPool<Conn> pool = new GenericObjectPool<>();

    /** Fills the pool with {@code size} connections and installs the reset on return. */
    public ReturnedAccessorReader(int size) {
        this(size, Conn::new);
    }

    private ReturnedAccessorReader(int size, java.util.function.Supplier<? extends Conn> connections) {
        for (int i = 0; i < size; i++) {
            pool.addObject(connections.get());
        }
        pool.onReturn(conn -> conn.setRows(0));
    }

    /** @return a reader whose connections are {@link SparedConn}s, for the fix's half of a test */
    public static ReturnedAccessorReader withSparedConnections(int size) {
        return new ReturnedAccessorReader(size, SparedConn::new);
    }

    /** The bug: the caller reads the row count through the getter after it returned the connection. */
    public int readAfterReturning() {
        Conn conn = pool.borrowObject();
        if (conn == null) {
            return -1;
        }
        conn.setRows(7);
        pool.returnObject(conn);
        return conn.getRows();
    }

    /** The fix: the caller reads what it needs, then returns the connection. */
    public int readBeforeReturning() {
        Conn conn = pool.borrowObject();
        if (conn == null) {
            return -1;
        }
        conn.setRows(7);
        int rows = conn.getRows();
        pool.returnObject(conn);
        return rows;
    }
}
