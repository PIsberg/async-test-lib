import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * Liquibase and H2 only, no agent. N threads of one JVM call update() on the same empty database at
 * once, then the lock table is read and the next release (one more changeset) is applied alone.
 * Run with -Dliquibase.changelogLockWaitTimeInMinutes=1. Arguments: threads, rounds.
 */
public class ConcurrentUpdate {
    public static void main(String[] args) throws Exception {
        int threads = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        for (int round = 0; round < rounds; round++) {
            String url = "jdbc:h2:mem:plain" + round + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
            CyclicBarrier start = new CyclicBarrier(threads);
            Map<String, Integer> outcomes = new TreeMap<>();
            List<Thread> all = new ArrayList<>();
            long begin = System.currentTimeMillis();
            for (int t = 0; t < threads; t++) {
                Thread thread = new Thread(() -> {
                    String outcome;
                    try {
                        start.await();
                        update(url, "changelog.sql");
                        outcome = "ok";
                    } catch (Throwable e) {
                        outcome = root(e);
                    }
                    synchronized (outcomes) {
                        outcomes.merge(outcome, 1, Integer::sum);
                    }
                });
                all.add(thread);
                thread.start();
            }
            for (Thread thread : all) thread.join();
            System.out.println("RESULT round " + round + " " + (System.currentTimeMillis() - begin) + " ms " + outcomes);
            System.out.println("RESULT   afterwards: " + state(url));
            long again = System.currentTimeMillis();
            String late;
            try {
                update(url, "changelog-next.sql");
                late = "ok";
            } catch (Throwable e) {
                late = root(e);
            }
            System.out.println("RESULT   a later update with one new changeset, alone: " + late + " (" + (System.currentTimeMillis() - again) + " ms); " + state(url));
        }
        System.exit(0);
    }

    static void update(String url, String changelog) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Liquibase liquibase = new Liquibase(changelog, new ClassLoaderResourceAccessor(),
                        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c)))) {
            liquibase.update("");
        }
    }

    static String root(Throwable e) {
        while (e.getCause() != null) e = e.getCause();
        String m = String.valueOf(e.getMessage()).replaceAll("\\s+", " ").replaceAll(" by .*", " by <host>");
        return e.getClass().getSimpleName() + ": " + m.substring(0, Math.min(90, m.length()));
    }

    static String state(String url) {
        StringBuilder out = new StringBuilder();
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement()) {
            for (String query : new String[] {"select 'locked=' || locked from databasechangeloglock", "select 'ledgerRows=' || count(*) from ledger", "select 'history=' || count(*) from databasechangelog"}) {
                try (ResultSet r = s.executeQuery(query)) {
                    while (r.next()) out.append(r.getString(1)).append(' ');
                } catch (Exception e) {
                    out.append("(no table) ");
                }
            }
        } catch (Exception e) {
            out.append(e.getMessage());
        }
        return out.toString();
    }
}
