package com.example;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.apache.cayenne.Cayenne;
import org.apache.cayenne.DataObject;
import org.apache.cayenne.ObjectContext;
import org.apache.cayenne.access.DbGenerator;
import org.apache.cayenne.configuration.server.ServerRuntime;
import org.apache.cayenne.log.JdbcEventLogger;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import javax.sql.DataSource;
import org.apache.cayenne.datasource.DataSourceBuilder;
import org.h2.jdbcx.JdbcConnectionPool;

/** A Cayenne runtime over in-memory H2 with one optimistically locked entity, Account(balance). */
public class Shop {
    public final DataSource pool;
    public final ServerRuntime runtime;

    public Shop(String name) throws Exception {
        this(name, "cayenne-shop.xml");
    }

    public Shop(String name, String project) throws Exception {
        pool = Boolean.getBoolean("probe.postgres") ? postgres() : h2(name);
        runtime = ServerRuntime.builder().addConfig(project).dataSource(pool).build();
        new DbGenerator(runtime.getDataDomain().getDefaultNode().getAdapter(), runtime.getDataDomain().getDataMaps().iterator().next(),
                runtime.getInjector().getInstance(JdbcEventLogger.class)).runGenerator(pool);
    }

    private static DataSource h2(String name) {
        JdbcConnectionPool h2 = JdbcConnectionPool.create("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa", "");
        h2.setMaxConnections(30);
        return h2;
    }

    /** An embedded PostgreSQL (Windows binaries) behind Cayenne's own connection pool. */
    private static DataSource postgres() throws Exception {
        String url = EmbeddedPostgres.start().getJdbcUrl("postgres", "postgres");
        return DataSourceBuilder.url(url).driver("org.postgresql.Driver").userName("postgres").password("").pool(1, 30).build();
    }

    public long create(int balance) {
        ObjectContext context = runtime.newContext();
        Account account = context.newObject(Account.class);
        account.writeProperty("balance", balance);
        context.commitChanges();
        return Cayenne.longPKForObject(account);
    }

    /** The balance a new context sees for an account looked up by primary key. */
    public int find(long id) {
        return balance((DataObject) Cayenne.objectForPK(runtime.newContext(), "Account", id));
    }

    public static int balance(DataObject account) {
        return (Integer) account.readProperty("balance");
    }

    /** The balance in the database row, read with plain JDBC. */
    public int row(long id) throws Exception {
        try (Connection c = pool.getConnection(); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT BALANCE FROM ACCOUNT WHERE ID = " + id)) {
            r.next();
            return r.getInt(1);
        }
    }
}
