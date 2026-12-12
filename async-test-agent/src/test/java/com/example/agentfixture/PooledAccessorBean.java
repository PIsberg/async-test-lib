package com.example.agentfixture;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * A connection lent by a commons-pool2-shaped pool and reached only through its accessors, the way
 * the agent's default mode sees Jedis's {@code JedisPool} (#2057): the default mode weaves getters
 * and setters, not field instructions, so the accessors are all it records.
 *
 * <p>{@link #borrow}, {@link #giveBack} and {@link #use} are the twin's steps, for a test to put in
 * order: a write after the connection went back races the next borrower's.
 */
public final class PooledAccessorBean {

    /** The state that changes hands, read and written through accessors only. */
    public static final class Conn {
        private int uses;

        public int getUses() {
            return uses;
        }

        public void setUses(int uses) {
            this.uses = uses;
        }
    }

    private final GenericObjectPool<Conn> pool = new GenericObjectPool<>();

    public PooledAccessorBean() {
        pool.addObject(new Conn());
    }

    /** Borrows the connection, uses it, returns it. */
    public void useThroughPool() {
        Conn conn = pool.borrowObject();
        if (conn != null) {
            use(conn);
            pool.returnObject(conn);
        }
    }

    /** Borrows the connection with a {@code Duration} wait, uses it, returns it (#2058). */
    public void useThroughTimedBorrow() {
        Conn conn = pool.borrowObject(java.time.Duration.ofMillis(5));
        if (conn != null) {
            use(conn);
            pool.returnObject(conn);
        }
    }

    /** Borrows the connection with a wait in milliseconds, uses it, returns it (#2058). */
    public void useThroughMillisBorrow() {
        Conn conn = pool.borrowObject(5L);
        if (conn != null) {
            use(conn);
            pool.returnObject(conn);
        }
    }

    /** @return the connection, or {@code null} while another thread holds it */
    public Conn borrow() {
        return pool.borrowObject();
    }

    /** @param conn the connection {@link #borrow} lent, given back */
    public void giveBack(Conn conn) {
        pool.returnObject(conn);
    }

    /** @param conn the connection to use, with no lock */
    public static void use(Conn conn) {
        conn.setUses(conn.getUses() + 1);
    }
}
