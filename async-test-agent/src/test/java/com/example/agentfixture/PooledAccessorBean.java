package com.example.agentfixture;

import com.example.unwoven.SharingPool;
import com.example.unwoven.SubclassedPool;
import com.example.unwoven.commons.pool2.impl.GenericKeyedObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;
import com.example.unwoven.commons.pool2.impl.SoftReferenceObjectPool;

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

    /**
     * A pool whose factory resets the connection as it comes back, the way a {@code passivateObject}
     * clears a connection's state on the returning thread, inside {@code returnObject} (#2141).
     */
    private final GenericObjectPool<Conn> resettingPool = new GenericObjectPool<>();

    private final GenericKeyedObjectPool<String, Conn> keyedPool = new GenericKeyedObjectPool<>();
    private final SoftReferenceObjectPool<Conn> softPool = new SoftReferenceObjectPool<>();
    private final SubclassedPool<Conn> subclassedPool = new SubclassedPool<>();
    private final SharingPool<Conn> sharingPool = new SharingPool<>();
    private final com.example.unwoven.tomcat.dbcp.pool2.impl.GenericObjectPool<Conn> tomcatPool =
            new com.example.unwoven.tomcat.dbcp.pool2.impl.GenericObjectPool<>();

    /** A generic pool reached only through the interface, as a {@code BasicDataSource} reaches it (#2121). */
    private final com.example.unwoven.commons.pool2.ObjectPool<Conn> interfacePool = new GenericObjectPool<>();
    private final com.example.unwoven.commons.pool2.KeyedObjectPool<String, Conn> keyedInterfacePool =
            new GenericKeyedObjectPool<>();
    /** The sharing pool, reached through the interface: its own borrowObject() lends with no lock. */
    private final com.example.unwoven.commons.pool2.ObjectPool<Conn> sharingThroughInterface = new SharingPool<>();

    /** Resets a connection on the borrowing thread, through javac's bridge, as the pool is about to lend it (#2208). */
    private static final class ActivatingFactory
            implements com.example.unwoven.commons.pool2.KeyedPooledObjectFactory<String, Conn> {
        @Override
        public void activateObject(String key, com.example.unwoven.commons.pool2.PooledObject<Conn> pooled) {
            pooled.getObject().setUses(0);
        }
    }

    private final GenericKeyedObjectPool<String, Conn> activatingPool = new GenericKeyedObjectPool<>();

    public PooledAccessorBean() {
        pool.addObject(new Conn());
        activatingPool.activateWith(new ActivatingFactory());
        activatingPool.addObject("db", new Conn());
        resettingPool.onReturn(conn -> conn.setUses(0));
        resettingPool.addObject(new Conn());
        keyedPool.addObject("db", new Conn());
        softPool.addObject(new Conn());
        subclassedPool.addObject(new Conn());
        sharingPool.addObject(new Conn());
        tomcatPool.addObject(new Conn());
        ((GenericObjectPool<Conn>) interfacePool).addObject(new Conn());
        ((GenericKeyedObjectPool<String, Conn>) keyedInterfacePool).addObject("db", new Conn());
        ((SharingPool<Conn>) sharingThroughInterface).addObject(new Conn());
    }

    /** @return the connection, borrowed through the ObjectPool interface, or {@code null} while lent (#2121) */
    public Conn borrowThroughInterface() {
        return interfacePool.borrowObject();
    }

    /** @param conn the connection {@link #borrowThroughInterface} lent, given back through the interface */
    public void giveBackThroughInterface(Conn conn) {
        interfacePool.returnObject(conn);
    }

    /** Borrows, uses and returns through the KeyedObjectPool interface (#2121). */
    public void useThroughKeyedInterface() {
        Conn conn = keyedInterfacePool.borrowObject("db");
        if (conn != null) {
            use(conn);
            keyedInterfacePool.returnObject("db", conn);
        }
    }

    /** @return the one connection the sharing pool hands every caller, borrowed through the interface */
    public Conn borrowSharedThroughInterface() {
        return sharingThroughInterface.borrowObject();
    }

    /** @param conn the connection {@link #borrowSharedThroughInterface} lent, given back through the interface */
    public void giveBackSharedThroughInterface(Conn conn) {
        sharingThroughInterface.returnObject(conn);
    }

    /** @return the connection of a pool named as Tomcat's DBCP copy names it, or {@code null} while lent (#2140) */
    public Conn borrowTomcat() {
        return tomcatPool.borrowObject();
    }

    /** @param conn the connection {@link #borrowTomcat} lent, given back */
    public void giveBackTomcat(Conn conn) {
        tomcatPool.returnObject(conn);
    }

    /** @return the soft pool's connection, or {@code null} while another thread holds it */
    public Conn borrowSoft() {
        return softPool.borrowObject();
    }

    /** @param conn the connection {@link #borrowSoft} lent, given back */
    public void giveBackSoft(Conn conn) {
        softPool.returnObject(conn);
    }

    /** @return the subclass-typed pool's connection, or {@code null} while another thread holds it */
    public Conn borrowSubclassed() {
        return subclassedPool.borrowObject();
    }

    /** @param conn the connection {@link #borrowSubclassed} lent, given back */
    public void giveBackSubclassed(Conn conn) {
        subclassedPool.returnObject(conn);
    }

    /** @return the one connection the sharing pool hands every caller, with no lock (#2121 review) */
    public Conn borrowShared() {
        return sharingPool.borrowObject();
    }

    /** @param conn the connection {@link #borrowShared} lent, given back */
    public void giveBackShared(Conn conn) {
        sharingPool.returnObject(conn);
    }

    /** Borrows the connection from a keyed pool, uses it, returns it under its key (#2121). */
    public void useThroughKeyedPool() {
        Conn conn = keyedPool.borrowObject("db");
        if (conn != null) {
            use(conn);
            keyedPool.returnObject("db", conn);
        }
    }

    /** {@link #useThroughKeyedPool} with a {@code Duration} wait after the key (#2121). */
    public void useThroughKeyedTimedBorrow() {
        Conn conn = keyedPool.borrowObject("db", java.time.Duration.ofMillis(5));
        if (conn != null) {
            use(conn);
            keyedPool.returnObject("db", conn);
        }
    }

    /** {@link #useThroughKeyedPool} with a wait in milliseconds after the key, two slots (#2121). */
    public void useThroughKeyedMillisBorrow() {
        Conn conn = keyedPool.borrowObject("db", 5L);
        if (conn != null) {
            use(conn);
            keyedPool.returnObject("db", conn);
        }
    }

    /** Borrows the connection from a soft reference pool, uses it, returns it (#2121). */
    public void useThroughSoftPool() {
        Conn conn = softPool.borrowObject();
        if (conn != null) {
            use(conn);
            softPool.returnObject(conn);
        }
    }

    /** Borrows through a call typed by a pool subclass, which javac names as the owner (#2121). */
    public void useThroughSubclassedPool() {
        Conn conn = subclassedPool.borrowObject();
        if (conn != null) {
            use(conn);
            subclassedPool.returnObject(conn);
        }
    }

    /** @return the keyed pool's connection, or {@code null} while another thread holds it */
    public Conn borrowKeyed() {
        return keyedPool.borrowObject("db", 5L);
    }

    /** @param conn the connection {@link #borrowKeyed} lent, given back under its key */
    public void giveBackKeyed(Conn conn) {
        keyedPool.returnObject("db", conn);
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

    /** Borrows from the pool that resets what comes back, uses the connection, returns it (#2141). */
    public void useThroughResettingPool() {
        Conn conn = resettingPool.borrowObject();
        if (conn != null) {
            use(conn);
            resettingPool.returnObject(conn);
        }
    }

    /** Borrows from the keyed pool that resets what it lends, uses the connection, returns it (#2208). */
    public void useThroughActivatingPool() {
        Conn conn = activatingPool.borrowObject("db");
        if (conn != null) {
            use(conn);
            activatingPool.returnObject("db", conn);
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
