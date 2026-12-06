package com.example.regressions.shardingsphere;

import com.zaxxer.hikari.HikariDataSource;
import org.apache.shardingsphere.driver.api.yaml.YamlShardingSphereDataSourceFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The setup of async-findings report 136: a ShardingSphereDataSource in standalone mode (the default,
 * in-memory repository) over two embedded H2 storage units, with {@code t_order} sharded by
 * {@code user_id} over the databases and {@code order_id} over two tables each, and Snowflake keys
 * for {@code order_id}. Standalone mode with the memory repository talks to nothing but H2.
 */
final class Shards {

    private static final AtomicInteger NAMES = new AtomicInteger();

    private static final String RULES = """
            mode:
              type: Standalone
            rules:
            - !SHARDING
              tables:
                t_order:
                  actualDataNodes: 'ds_${0..1}.t_order_${0..1}'
                  databaseStrategy: {standard: {shardingColumn: USER_ID, shardingAlgorithmName: dbmod}}
                  tableStrategy: {standard: {shardingColumn: ORDER_ID, shardingAlgorithmName: tbmod}}
                  keyGenerateStrategy: {column: ORDER_ID, keyGeneratorName: snow}
              shardingAlgorithms:
                dbmod: {type: INLINE, props: {algorithm-expression: 'ds_${USER_ID % 2}'}}
                tbmod: {type: INLINE, props: {algorithm-expression: 't_order_${ORDER_ID % 2}'}}
              keyGenerators:
                snow: {type: SNOWFLAKE}
            """;

    private Shards() { /* static helpers */ }

    /** A new data source over two new in-memory H2 databases, so no two tests share metadata. */
    static DataSource open() throws SQLException {
        return open(false);
    }

    static DataSource open(boolean ownParser) throws SQLException {
        int name = NAMES.incrementAndGet();
        Map<String, DataSource> units = new LinkedHashMap<>();
        for (int i = 0; i < 2; i++) {
            HikariDataSource unit = new HikariDataSource();
            unit.setJdbcUrl("jdbc:h2:mem:shards" + name + "_ds" + i + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
            unit.setUsername("sa");
            unit.setPassword("");
            unit.setMaximumPoolSize(32);
            try (Connection c = unit.getConnection(); Statement s = c.createStatement()) {
                for (int t = 0; t < 2; t++) {
                    s.execute("CREATE TABLE t_order_" + t + " (order_id BIGINT PRIMARY KEY, user_id INT, status VARCHAR(20))");
                }
            }
            units.put("ds_" + i, unit);
        }
        try {
            String rules = ownParser ? RULES + """
            - !SQL_PARSER
              sqlStatementCache: {initialCapacity: 2001, maximumSize: 65535}
              parseTreeCache: {initialCapacity: 129, maximumSize: 1024}
            """ : RULES;
            return YamlShardingSphereDataSourceFactory.createDataSource(units, rules.getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new SQLException(e);
        }
    }

    /** Inserts one order through the sharded table; the data source generates {@code order_id}. */
    static void insertOrder(DataSource ds, int userId) throws SQLException {
        try (Connection c = ds.getConnection();
             PreparedStatement p = c.prepareStatement("INSERT INTO t_order (user_id, status) VALUES (?, ?)")) {
            p.setInt(1, userId);
            p.setString(2, "new");
            p.executeUpdate();
        }
    }

    /** Rows in the logical {@code t_order}, counted on every shard. */
    static int countOrders(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT order_id FROM t_order")) {
            int n = 0;
            while (r.next()) {
                n++;
            }
            return n;
        }
    }

    /** Closes the data source and its storage units. */
    static void close(DataSource ds) throws Exception {
        ((AutoCloseable) ds).close();
    }
}
