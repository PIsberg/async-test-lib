package com.example.agentfixture;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * A pooled session used through an ordinary method, neither a getter nor a setter (#2207). The
 * method touches no accessor, so only the hook at its entry can tell the agent's default mode that
 * the session was used. Records nothing itself.
 */
public final class ReturnedSessionCaller {

    /** A pooled session whose work is an ordinary method. */
    public static class Session implements AutoCloseable {
        private int queries;

        public int query(String text) {
            queries++;
            return execute(text);
        }

        /** What {@link #query} does underneath; no second use of the session. */
        protected int execute(String text) {
            return text.length();
        }

        /** What the pool runs on a session that comes back, inside {@code returnObject}. */
        public void reset() {
            queries = 0;
        }

        /** Does nothing the second time, as a {@code close()} may be called twice, though it calls on. */
        @Override
        public void close() {
            queries = -execute("close");
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }

        @Override
        public int hashCode() {
            return 7;
        }

        @Override
        public String toString() {
            return "session";
        }
    }

    /** The session of a caller that runs the fix, so a finding names which caller it came from. */
    public static final class SparedSession extends Session {
    }

    private final GenericObjectPool<Session> pool = new GenericObjectPool<>();

    /** One thread kept across rounds, so it is the last returner of a session it is handed again. */
    private final ExecutorService helper = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "session-helper");
        thread.setDaemon(true);
        return thread;
    });

    /** Fills the pool with {@code size} sessions and has it reset each one on return. */
    public ReturnedSessionCaller(int size) {
        this(size, Session::new);
    }

    private ReturnedSessionCaller(int size, java.util.function.Supplier<? extends Session> sessions) {
        for (int i = 0; i < size; i++) {
            pool.addObject(sessions.get());
        }
        pool.onReturn(Session::reset);
    }

    /** @return a caller whose sessions are {@link SparedSession}s, for the fix's half of a test */
    public static ReturnedSessionCaller withSparedSessions(int size) {
        return new ReturnedSessionCaller(size, SparedSession::new);
    }

    /** The bug: the caller runs another query on the session it returned. */
    public int queryAfterReturning() {
        Session session = pool.borrowObject();
        if (session == null) {
            return -1;
        }
        pool.returnObject(session);
        return session.query("select 1");
    }

    /**
     * The fix: the query runs before the return. What follows the return names, compares or closes
     * the session, which a caller may do with one it no longer holds.
     */
    public int queryBeforeReturning() {
        Session session = pool.borrowObject();
        if (session == null) {
            return -1;
        }
        int rows = session.query("select 1");
        pool.returnObject(session);
        session.close();
        return rows + session.toString().length() + (session.equals(this) ? 1 : 0);
    }

    /**
     * Correct code whose second lease no woven call site shows (#2207 review): it is borrowed through
     * a method reference, so the session still looks returned while this caller rightly uses it.
     */
    public int queryUnderALeaseTakenByMethodReference() {
        queryBeforeReturning();
        Supplier<Session> borrow = pool::borrowObject;
        Session session = borrow.get();
        if (session == null) {
            return -1;
        }
        int rows = session.query("select 2");
        pool.returnObject(session);
        return rows;
    }

    /** Correct code that borrows here and lets another thread use the session and give it back (#2207 review). */
    public int queryOnAnotherThread() throws Exception {
        Session session = pool.borrowObject();
        if (session == null) {
            return -1;
        }
        return helper.submit(() -> {
            int rows = session.query("select 3");
            pool.returnObject(session);
            return rows;
        }).get();
    }
}
