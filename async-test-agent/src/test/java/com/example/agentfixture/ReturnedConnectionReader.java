package com.example.agentfixture;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * A commons-pool2-shaped pool lending connections whose state lives in a plain field, read and
 * written by woven field instructions (#2183). Records nothing: the woven {@code borrowObject},
 * {@code returnObject} and field accesses are the only feed.
 *
 * <p>The pool resets each connection as it comes back, on the returning thread and inside
 * {@code returnObject}, the way a factory's {@code passivateObject} does in commons-pool2 (#2141):
 * that write is the pool's, and must not read as the caller's.
 */
public final class ReturnedConnectionReader {

    /** A pooled connection with one field of state. */
    public static final class Conn {
        int rows;
    }

    private final GenericObjectPool<Conn> pool = new GenericObjectPool<>();

    /** Fills the pool with {@code size} connections and installs the reset on return. */
    public ReturnedConnectionReader(int size) {
        for (int i = 0; i < size; i++) {
            pool.addObject(new Conn());
        }
        pool.onReturn(conn -> conn.rows = 0);
    }

    /** The bug: the caller reads the row count after it returned the connection. */
    public int readAfterReturning() {
        Conn conn = pool.borrowObject();
        if (conn == null) {
            return -1;
        }
        conn.rows = 7;
        pool.returnObject(conn);
        return conn.rows;
    }

    /** The fix: the caller reads what it needs, then returns the connection. */
    public int readBeforeReturning() {
        Conn conn = pool.borrowObject();
        if (conn == null) {
            return -1;
        }
        conn.rows = 7;
        int rows = conn.rows;
        pool.returnObject(conn);
        return rows;
    }
}
