package com.example;

import java.io.File;
import java.nio.file.Files;
import java.sql.*;
import io.questdb.ServerMain;

/** One in-process QuestDB server on a fresh directory, reached over the PostgreSQL wire protocol. */
public final class Db implements AutoCloseable {
    static final int PG = 18812;
    private final ServerMain server;

    private Db(ServerMain server) {
        this.server = server;
    }

    public static Db start() throws Exception {
        File root = Files.createTempDirectory("qdb").toFile();
        File conf = new File(root, "conf");
        conf.mkdirs();
        Files.writeString(new File(conf, "server.conf").toPath(), String.join("\n",
                "pg.net.bind.to=127.0.0.1:" + PG,
                "http.net.bind.to=127.0.0.1:19000",
                "http.min.enabled=false",
                "line.tcp.enabled=false",
                "line.udp.enabled=false",
                "telemetry.enabled=false",
                "shared.worker.count=4", ""));
        ServerMain server = ServerMain.create(root.getAbsolutePath(), java.util.Map.of());
        server.start();
        return new Db(server);
    }

    public Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + PG + "/qdb?sslmode=disable", "admin", "quest");
    }

    public static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    public static long one(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    /** Waits until the table has applied every transaction it accepted; false if it is suspended or stuck. */
    public static boolean applied(Connection c, String table) throws Exception {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            try (Statement s = c.createStatement();
                    ResultSet r = s.executeQuery("select suspended, writerTxn, sequencerTxn, errorMessage from wal_tables() where name = '" + table + "'")) {
                if (r.next()) {
                    if (r.getBoolean(1)) {
                        System.out.println("  table " + table + " SUSPENDED: " + r.getString(4));
                        return false;
                    }
                    if (r.getLong(2) == r.getLong(3)) {
                        return true;
                    }
                }
            }
            Thread.sleep(100);
        }
        return false;
    }

    @Override
    public void close() {
        server.close();
    }
}
