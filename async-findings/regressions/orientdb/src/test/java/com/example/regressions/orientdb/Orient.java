package com.example.regressions.orientdb;

import com.orientechnologies.orient.core.config.OGlobalConfiguration;
import com.orientechnologies.orient.core.db.ODatabasePool;
import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.db.OrientDB;
import com.orientechnologies.orient.core.db.OrientDBConfig;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.sql.executor.OResultSet;

import java.util.logging.Level;
import java.util.logging.Logger;

/** An embedded OrientDB holding one in-memory database, and a pool every worker takes its own session from. */
final class Orient implements AutoCloseable {

    private final OrientDB orient;
    private final ODatabasePool pool;

    Orient(String name) {
        Logger.getLogger("").setLevel(Level.SEVERE);
        orient = new OrientDB("embedded:", "root", "rootpw", OrientDBConfig.builder()
                .addConfig(OGlobalConfiguration.CREATE_DEFAULT_USERS, false).build());
        orient.execute("create database " + name + " memory users (admin identified by 'adminpw' role admin)").close();
        pool = new ODatabasePool(orient, name, "admin", "adminpw", OrientDBConfig.builder()
                .addConfig(OGlobalConfiguration.DB_POOL_MAX, 16).build());
    }

    /** A session of the pool, bound to the calling thread until closed. */
    ODatabaseSession session() {
        return pool.acquire();
    }

    void command(String... statements) {
        try (ODatabaseSession s = session()) {
            for (String statement : statements) {
                s.command(statement).close();
            }
        }
    }

    ORID rid(String query) {
        try (ODatabaseSession s = session(); OResultSet r = s.query(query)) {
            return r.next().getIdentity().orElseThrow();
        }
    }

    long count(String query) {
        try (ODatabaseSession s = session(); OResultSet r = s.query(query)) {
            return ((Number) r.next().getProperty("n")).longValue();
        }
    }

    /** Runs {@code change} in the open transaction of {@code s}, commits, and returns whether the commit was refused. */
    static boolean refused(ODatabaseSession s, Runnable change) {
        try {
            change.run();
            s.commit();
            return false;
        } catch (RuntimeException e) {
            if (s.getTransaction().isActive()) {
                s.rollback();
            }
            return true;
        }
    }

    @Override
    public void close() {
        pool.close();
        orient.close();
    }
}
