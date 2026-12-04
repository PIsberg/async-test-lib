package com.example;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.*;
import org.apache.ignite.Ignite;
import org.apache.ignite.IgniteServer;
import org.apache.ignite.InitParameters;
import org.apache.ignite.sql.ResultSet;
import org.apache.ignite.sql.SqlRow;
import org.apache.ignite.table.KeyValueView;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.Transaction;

/** One embedded Ignite 3 node on free loopback ports, as a one-node cluster. */
public final class Node implements AutoCloseable {
    private final IgniteServer server;
    public final Ignite ignite;
    public static volatile int clientPort;

    private Node(IgniteServer server) {
        this.server = server;
        this.ignite = server.api();
    }

    public static Node start() throws IOException {
        Path dir = Files.createTempDirectory("ignite3");
        int net = free(), client = free(), rest = free();
        String config = "ignite { network: { port: " + net + ", nodeFinder: { netClusterNodes: [ \"localhost:" + net + "\" ] } },"
                + " clientConnector.port: " + client + ", rest.port: " + rest + ", failureHandler.dumpThreadsOnFailure: false }";
        Path file = Files.writeString(dir.resolve("ignite-config.conf"), config);
        IgniteServer server = IgniteServer.start("probe", file, dir.resolve("work"));
        clientPort = client;
        server.initCluster(InitParameters.builder().metaStorageNodes(server).clusterName("probe").build());
        return new Node(server);
    }

    private static int free() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    public void sql(String statement, Object... args) {
        try (ResultSet<SqlRow> r = ignite.sql().execute((Transaction) null, statement, args)) {
            while (r.hasNext()) r.next();
        }
    }

    public long number(Transaction tx, String query, Object... args) {
        try (ResultSet<SqlRow> r = ignite.sql().execute(tx, query, args)) {
            return ((Number) r.next().value(0)).longValue();
        }
    }

    public KeyValueView<Tuple, Tuple> kv(String table) {
        return ignite.tables().table(table).keyValueView();
    }

    public static Tuple key(int id) {
        return Tuple.create().set("id", id);
    }

    public static Tuple value(long v) {
        return Tuple.create().set("v", v);
    }

    @Override
    public void close() {
        server.shutdown();
    }
}
