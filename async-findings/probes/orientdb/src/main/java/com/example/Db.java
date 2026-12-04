package com.example;

import com.orientechnologies.common.concur.ONeedRetryException;
import com.orientechnologies.orient.core.db.*;
import com.orientechnologies.orient.core.sql.executor.OResult;
import com.orientechnologies.orient.core.sql.executor.OResultSet;
import java.io.IOException;
import java.nio.file.*;

/** An embedded OrientDB with one database and a session pool. */
public final class Db implements AutoCloseable {
    public final Path dir;
    public final ODatabaseType type;
    public OrientDB orient;
    public ODatabasePool pool;

    private Db(Path dir, ODatabaseType type) {
        this.dir = dir;
        this.type = type;
    }

    public static Db start(ODatabaseType type) throws IOException {
        Db db = new Db(Files.createTempDirectory("orient"), type);
        db.open();
        db.orient.execute("create database t " + type.name().toLowerCase() + " users (admin identified by 'adminpw' role admin)").close();
        db.pool = new ODatabasePool(db.orient, "t", "admin", "adminpw",
                OrientDBConfig.builder().addConfig(com.orientechnologies.orient.core.config.OGlobalConfiguration.DB_POOL_MAX, 64).build());
        return db;
    }

    private void open() {
        orient = new OrientDB("embedded:" + dir, "root", "rootpw",
                OrientDBConfig.builder().addConfig(com.orientechnologies.orient.core.config.OGlobalConfiguration.CREATE_DEFAULT_USERS, false).build());
    }

    /** Close the engine and open the same files again. */
    public void reopen() {
        pool.close();
        orient.close();
        open();
        pool = new ODatabasePool(orient, "t", "admin", "adminpw");
    }

    public ODatabaseSession session() {
        return pool.acquire();
    }

    public void ddl(String... statements) {
        try (ODatabaseSession s = session()) {
            for (String statement : statements) s.command(statement).close();
        }
    }

    public long one(String query, Object... args) {
        try (ODatabaseSession s = session(); OResultSet r = s.query(query, args)) {
            OResult row = r.next();
            return ((Number) row.getProperty("n")).longValue();
        }
    }

    public interface Work {
        void run();
    }

    /** Runs work until it stops failing with the retryable conflict exception; returns the number of conflicts. */
    public static int retrying(ODatabaseSession s, Work work) {
        for (int conflicts = 0; ; conflicts++) {
            try {
                work.run();
                return conflicts;
            } catch (ONeedRetryException e) {
                if (s.getTransaction().isActive()) s.rollback();
                s.getLocalCache().clear();
                if (conflicts > 10_000) throw e;
                Thread.yield();
            }
        }
    }

    @Override
    public void close() {
        pool.close();
        orient.close();
    }
}
