import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * Liquibase and H2 only, no agent. Each thread updates a database of its own (the multi-tenant or
 * several-data-sources case), after one warm-up update on yet another database. Counts how many of
 * those databases keep a locked lock row although their update returned normally.
 * Arguments: threads, rounds.
 */
public class TenantUpdate {
    public static void main(String[] args) throws Exception {
        int threads = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        update("jdbc:h2:mem:warmup;DB_CLOSE_DELAY=-1");
        AtomicInteger returned = new AtomicInteger(), threw = new AtomicInteger(), stuck = new AtomicInteger();
        for (int round = 0; round < rounds; round++) {
            CyclicBarrier start = new CyclicBarrier(threads);
            List<Thread> all = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                String url = "jdbc:h2:mem:tenant" + round + "_" + t + ";DB_CLOSE_DELAY=-1";
                Thread thread = new Thread(() -> {
                    try {
                        start.await();
                        update(url);
                        returned.incrementAndGet();
                        if (locked(url)) stuck.incrementAndGet();
                    } catch (Throwable e) {
                        if (threw.incrementAndGet() == 1) System.out.println("RESULT first failure: " + e);
                    }
                });
                all.add(thread);
                thread.start();
            }
            for (Thread thread : all) thread.join();
        }
        System.out.println("RESULT threads=" + threads + " updates=" + threads * rounds + " returnedNormally=" + returned + " threw=" + threw
                + " returnedButLockStillHeld=" + stuck);
        System.exit(0);
    }

    static void update(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Liquibase liquibase = new Liquibase("changelog.sql", new ClassLoaderResourceAccessor(),
                        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c)))) {
            liquibase.update("");
        }
    }

    static boolean locked(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("select locked from databasechangeloglock")) {
            r.next();
            return r.getBoolean(1);
        }
    }
}
