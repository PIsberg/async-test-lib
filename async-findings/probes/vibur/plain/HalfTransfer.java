import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.vibur.dbcp.ViburDBCPDataSource;

/**
 * A transfer that fails between its two updates, written the usual way: auto-commit off, two updates, commit,
 * all in try-with-resources. Then a second borrower of the same connection (pool of one) writes an
 * unrelated row and commits. Two accounts of 100: the total must stay 200.
 *
 * The failure is the application's own exception, or with a mode ending "-sqlerror" the database's.
 * Modes: "vibur" (defaults), "vibur-reset" (resetDefaultsAfterUse with auto-commit on),
 * "vibur-reset-manual" (resetDefaultsAfterUse with auto-commit off), "hikari" (control).
 * The class path is the probe's plus com.zaxxer:HikariCP:7.1.0, which only this program needs.
 */
public class HalfTransfer {
    static final String URL = "jdbc:h2:mem:transfer;DB_CLOSE_DELAY=-1";

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        try (Connection c = DriverManager.getConnection(URL, "sa", ""); Statement s = c.createStatement()) {
            s.execute("create table account(id int primary key, balance int check (balance <= 100))");
            s.execute("create table audit(note varchar)");
            s.execute("insert into account values (1, 100), (2, 100)");
        }
        DataSource pool;
        if (mode.startsWith("hikari")) {
            HikariDataSource h = new HikariDataSource();
            h.setJdbcUrl(URL);
            h.setUsername("sa");
            h.setPassword("");
            h.setMaximumPoolSize(1);
            pool = h;
        } else {
            ViburDBCPDataSource v = new ViburDBCPDataSource();
            v.setJdbcUrl(URL);
            v.setUsername("sa");
            v.setPassword("");
            v.setPoolInitialSize(1);
            v.setPoolMaxSize(1);
            if (mode.startsWith("vibur-reset")) {
                v.setResetDefaultsAfterUse(true);
                v.setDefaultAutoCommit(!mode.contains("manual"));
            }
            v.start();
            pool = v;
        }
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.executeUpdate("update account set balance = balance - 30 where id = 1");
            if (mode.endsWith("sqlerror")) {
                s.executeUpdate("update account set balance = balance + 30 where id = 2");   // 130: refused by the database
            } else {
                throw new IllegalStateException("the receiving account is frozen");   // refused by the application
            }
            s.executeUpdate("update account set balance = balance + 30 where id = 2");
            c.commit();
        } catch (SQLException | IllegalStateException expected) {
            // the transfer failed; commit was never reached
        }
        System.out.println("RESULT " + mode + " afterClose total=" + total());
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            boolean autoCommit = c.getAutoCommit();
            int seen;
            try (ResultSet r = s.executeQuery("select sum(balance) from account")) {
                r.next();
                seen = r.getInt(1);
            }
            c.setAutoCommit(false);
            s.executeUpdate("insert into audit values ('unrelated')");
            c.commit();
            System.out.println("RESULT " + mode + " nextBorrower autoCommit=" + autoCommit + " sees=" + seen + " afterItsCommit total=" + total());
        }
        System.exit(0);
    }

    static int total() throws SQLException {
        try (Connection c = DriverManager.getConnection(URL, "sa", ""); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("select sum(balance) from account")) {
            r.next();
            return r.getInt(1);
        }
    }
}
