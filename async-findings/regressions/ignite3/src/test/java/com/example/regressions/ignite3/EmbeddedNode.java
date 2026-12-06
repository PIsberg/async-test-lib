package com.example.regressions.ignite3;

import org.apache.ignite.Ignite;
import org.apache.ignite.IgniteServer;
import org.apache.ignite.InitParameters;
import org.apache.ignite.sql.ResultSet;
import org.apache.ignite.sql.SqlRow;
import org.apache.ignite.table.KeyValueView;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.Transaction;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * One embedded Ignite 3 node on free loopback ports, initialized as a one-node cluster. Its work
 * directory is under {@code target/}, not a JUnit {@code @TempDir}: a node that fails to stop on
 * Windows keeps its RocksDB and Raft files open, and a {@code @TempDir} that cannot be deleted
 * fails the test.
 *
 * <p>Ignite 3.1.0 has no usage statistics or update check to turn off: the decompressed classes
 * of all 67 of its jars name no host but documentation links and {@code http://localhost}. The
 * OTLP metrics exporter in {@code ignite-metrics-exporter-otlp} sends nothing unless configured,
 * and this configuration names no exporter.
 */
final class EmbeddedNode implements AutoCloseable {

    private final IgniteServer server;
    final Ignite ignite;

    private EmbeddedNode(IgniteServer server) {
        this.server = server;
        this.ignite = server.api();
    }

    static EmbeddedNode start() throws IOException {
        Path dir = Files.createDirectories(Path.of("target", "ignite3-" + System.nanoTime()));
        int net = free();
        int client = free();
        int rest = free();
        String config = "ignite { network: { port: " + net + ", nodeFinder: { netClusterNodes: [ \"localhost:" + net + "\" ] } },"
                + " clientConnector.port: " + client + ", rest.port: " + rest + ", failureHandler.dumpThreadsOnFailure: false }";
        Path file = Files.writeString(dir.resolve("ignite-config.conf"), config);
        IgniteServer server = IgniteServer.start("regression", file, dir.resolve("work"));
        server.initCluster(InitParameters.builder().metaStorageNodes(server).clusterName("regression").build());
        return new EmbeddedNode(server);
    }

    private static int free() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    void sql(String statement, Object... args) {
        try (ResultSet<SqlRow> r = ignite.sql().execute((Transaction) null, statement, args)) {
            while (r.hasNext()) {
                r.next();
            }
        }
    }

    long number(String query, Object... args) {
        try (ResultSet<SqlRow> r = ignite.sql().execute((Transaction) null, query, args)) {
            return ((Number) r.next().value(0)).longValue();
        }
    }

    KeyValueView<Tuple, Tuple> kv(String table) {
        return ignite.tables().table(table).keyValueView();
    }

    static Tuple key(int id) {
        return Tuple.create().set("id", id);
    }

    static Tuple value(long v) {
        return Tuple.create().set("v", v);
    }

    @Override
    public void close() {
        server.shutdown();
    }
}
