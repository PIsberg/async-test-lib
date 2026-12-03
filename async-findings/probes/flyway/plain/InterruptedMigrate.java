import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.flywaydb.core.Flyway;

/**
 * Flyway and H2 only, no agent. A user that may not create schemas migrates into a new one, so schema
 * creation fails and Flyway retries with one-second sleeps. The migrating thread is interrupted
 * after 1.5 s; prints how long migrate() ran on and whether the interrupt status survived.
 */
public class InterruptedMigrate {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:h2:mem:intr;DB_CLOSE_DELAY=-1";
        // held open for the whole run, so the in-memory database stays
        Connection admin = DriverManager.getConnection(url, "sa", "");
        try (Statement s = admin.createStatement()) {
            s.execute("create user lim password 'lim'");
        }
        for (boolean interrupt : new boolean[] {false, true}) {
            long[] end = new long[1];
            String[] result = new String[1];
            Thread t = new Thread(() -> {
                try {
                    Flyway.configure().dataSource("jdbc:h2:mem:intr", "lim", "lim").schemas("NEW_SCHEMA").load().migrate();
                    result[0] = "returned";
                } catch (Exception e) {
                    result[0] = "threw " + e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage()).replaceAll("\\s+", " ").substring(0, 220);
                }
                end[0] = System.currentTimeMillis();
                result[0] += ", interrupt status afterwards=" + Thread.currentThread().isInterrupted();
            });
            long begin = System.currentTimeMillis();
            t.start();
            Thread.sleep(1500);
            if (interrupt) t.interrupt();
            t.join();
            System.out.println("interrupted=" + interrupt + " ran " + (end[0] - begin) + " ms, " + result[0]);
        }
    }
}
