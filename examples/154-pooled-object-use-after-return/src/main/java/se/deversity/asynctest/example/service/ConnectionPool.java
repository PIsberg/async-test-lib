package se.deversity.asynctest.example.service;

import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * A last-in-first-out pool of connections, the order most connection pools use so a warm
 * connection is reused first.
 *
 * <p>{@link #lenient} accepts any release; {@link #strict} ignores a release of a connection it
 * has not lent, as commons-pool2 refuses one. {@link Listener} is where a test watches the leases.
 */
public final class ConnectionPool {

    /** Told about each lease change the pool accepts. */
    public interface Listener {
        /** A listener that watches nothing. */
        Listener NONE = new Listener() { };

        /**
         * A borrower took {@code connection}.
         *
         * @param pool       the pool
         * @param connection the connection lent
         */
        default void borrowed(ConnectionPool pool, Connection connection) { }

        /**
         * The pool accepted {@code connection} back.
         *
         * @param pool       the pool
         * @param connection the connection returned
         */
        default void returned(ConnectionPool pool, Connection connection) { }
    }

    /** A connection; {@code send} stands for any use of it. */
    public static final class Connection {
        private final int id;

        Connection(int id) {
            this.id = id;
        }

        /** @return this connection's number */
        public int id() {
            return id;
        }
    }

    private final boolean strict;
    private final Listener listener;
    private final Deque<Connection> idle = new ConcurrentLinkedDeque<>();
    private final Set<Connection> lent = ConcurrentHashMap.newKeySet();

    private ConnectionPool(boolean strict, Listener listener, int size) {
        this.strict = strict;
        this.listener = listener;
        for (int i = 0; i < size; i++) {
            idle.addFirst(new Connection(i));
        }
    }

    /**
     * @param listener where a test watches
     * @param size     how many connections the pool starts with
     * @return a pool that accepts any release
     */
    public static ConnectionPool lenient(Listener listener, int size) {
        return new ConnectionPool(false, listener, size);
    }

    /**
     * @param listener where a test watches
     * @param size     how many connections the pool starts with
     * @return a pool that ignores a release of a connection it has not lent
     */
    public static ConnectionPool strict(Listener listener, int size) {
        return new ConnectionPool(true, listener, size);
    }

    /**
     * @return the most recently returned idle connection
     * @throws IllegalStateException when none is idle
     */
    public Connection borrow() {
        Connection c = idle.pollFirst();
        if (c == null) {
            throw new IllegalStateException("pool exhausted");
        }
        lent.add(c);
        listener.borrowed(this, c);
        return c;
    }

    /** @param c the connection to give back */
    public void release(Connection c) {
        if (!lent.remove(c) && strict) {
            return;
        }
        listener.returned(this, c);      // before the next borrower can take it
        idle.addFirst(c);
    }
}
