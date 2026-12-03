package com.example;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.apache.cayenne.Cayenne;
import org.apache.cayenne.PersistentObject;
import org.apache.cayenne.ObjectContext;
import org.apache.cayenne.access.DbGenerator;
import org.apache.cayenne.CayenneRuntime;
import org.apache.cayenne.log.SQLLogger;
import org.h2.jdbcx.JdbcConnectionPool;

/** A Cayenne runtime over in-memory H2 with one optimistically locked entity, Account(balance). */
public class Shop {
    public final JdbcConnectionPool pool;
    public final CayenneRuntime runtime;

    public Shop(String name) throws Exception {
        this(name, "cayenne-shop.xml");
    }

    public Shop(String name, String project) throws Exception {
        pool = JdbcConnectionPool.create("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa", "");
        pool.setMaxConnections(30);
        runtime = CayenneRuntime.builder().addConfig(project).dataSource(pool).build();
        new DbGenerator(runtime.getDataDomain().getDefaultNode().getAdapter(), runtime.getDataDomain().getDataMaps().iterator().next(),
                runtime.getInjector().getInstance(SQLLogger.class)).runGenerator(pool);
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
        return balance(runtime.newContext().objectForPK(Account.class, id));
    }

    public static int balance(PersistentObject account) {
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
