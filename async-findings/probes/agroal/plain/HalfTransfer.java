import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import javax.sql.DataSource;

/**
 * The ordinary hand-written transaction: auto-commit off, debit, credit, commit, in try-with-resources.
 * The credit fails, so commit is never reached and the connection is closed by try-with-resources.
 * Modes: "agroal" (pool configured auto-commit on, the default), "agroal-autocommit-off", "hikari" (control).
 * The class path is the probe's plus com.zaxxer:HikariCP:7.1.0, which only this program needs.
 */
public class HalfTransfer {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:h2:mem:half;DB_CLOSE_DELAY=-1";
        DataSource pool;
        if (args[0].equals("hikari")) {
            com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
            config.setJdbcUrl(url);
            config.setMaximumPoolSize(1);
            pool = new com.zaxxer.hikari.HikariDataSource(config);
        } else {
            boolean autoCommit = args[0].equals("agroal");
            pool = AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(p -> p
                    .maxSize(1).connectionFactoryConfiguration(f -> f.jdbcUrl(url).autoCommit(autoCommit))));
        }
        run(pool, "create table account(id int primary key, balance int not null check (balance <= 100))",
                "insert into account values (1, 100)", "insert into account values (2, 100)");
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.executeUpdate("update account set balance = balance - 30 where id = 1");
            s.executeUpdate("update account set balance = balance + 30 where id = 2");   // breaks the check constraint
            c.commit();
        } catch (Exception e) {
            System.out.println("RESULT " + args[0] + " credit failed: " + e.getClass().getSimpleName());
        }
        System.out.println("RESULT " + args[0] + " afterClose total=" + total(pool));
        // the next, unrelated user of the same physical connection commits its own work
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.executeQuery("select 1").close();
            c.commit();
        }
        System.out.println("RESULT " + args[0] + " afterNextUsersCommit total=" + total(pool) + " (200 means the failed transfer left no trace)");
        System.exit(0);
    }

    static void run(DataSource pool, String... sql) throws Exception {
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            for (String one : sql) s.execute(one);
            if (!c.getAutoCommit()) c.commit();
        }
    }

    static int total(DataSource pool) throws Exception {
        try (java.sql.Connection observer = java.sql.DriverManager.getConnection("jdbc:h2:mem:half");
             Statement s = observer.createStatement(); ResultSet r = s.executeQuery("select sum(balance) from account")) {
            r.next();
            return r.getInt(1);
        }
    }
}
