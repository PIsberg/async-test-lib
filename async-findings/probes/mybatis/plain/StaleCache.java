import java.sql.Connection;
import java.sql.Statement;
import org.apache.ibatis.annotations.CacheNamespace;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;

/**
 * Agent-free, library-free repro (MyBatis and H2 only), one thread, two sessions. Session A reads a
 * row, session B updates it and commits, session A commits afterwards. A's commit puts the old row
 * into the second-level cache after B's flush, and every later session reads it.
 * Run: java -cp mybatis-3.6.0.jar;h2-2.5.252.jar StaleCache.java
 */
public class StaleCache {
    @CacheNamespace
    public interface Accounts {
        @Select("select balance from accounts where id = 1")
        int balance();

        @Update("update accounts set balance = 0 where id = 1")
        int drain();
    }

    public static void main(String[] args) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:stale;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table accounts(id int primary key, balance int)");
            s.execute("insert into accounts values(1, 100)");
        }
        Configuration cfg = new Configuration(new Environment("t", new JdbcTransactionFactory(), ds));
        cfg.addMapper(Accounts.class);
        SqlSessionFactory f = new SqlSessionFactoryBuilder().build(cfg);

        try (SqlSession a = f.openSession()) {
            System.out.println("A reads " + a.getMapper(Accounts.class).balance());
            try (SqlSession b = f.openSession()) {
                b.getMapper(Accounts.class).drain();
                b.commit();
            }
            a.commit();
        }
        for (int i = 1; i <= 3; i++) {
            try (SqlSession s = f.openSession()) {
                System.out.println("new session " + i + " reads " + s.getMapper(Accounts.class).balance());
                s.commit();
            }
        }
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             var r = s.executeQuery("select balance from accounts where id = 1")) {
            r.next();
            System.out.println("database holds " + r.getInt(1));
        }
    }
}
