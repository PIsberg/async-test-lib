import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A pool of two. Each trial closes one handle from two threads at once, then borrows both
 * connections and asks the database whether they are the same session. Stops after 20 bad trials.
 */
public class DoubleClose {
    public static void main(String[] args) throws Exception {
        AgroalDataSource pool = AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(p -> p
                .maxSize(2).connectionFactoryConfiguration(f -> f.jdbcUrl("jdbc:h2:mem:twice;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE").autoCommit(true))));
        boolean concurrent = args[0].equals("concurrent");
        int trials = 20000;
        AtomicInteger same = new AtomicInteger(), threw = new AtomicInteger();
        int broken = 0, i = 0;
        String firstBroken = null;
        for (; i < trials && broken < 20 && same.get() < 20; i++) {
            try {
            Connection c = pool.getConnection();
            Runnable close = () -> {
                try { c.close(); } catch (Exception e) { threw.incrementAndGet(); }
            };
            if (concurrent) {
                CyclicBarrier go = new CyclicBarrier(2);
                Thread other = Thread.ofPlatform().start(() -> { await(go); close.run(); });
                await(go);
                close.run();
                other.join();
            } else {
                close.run();
                close.run();
            }
            try (Connection a = pool.getConnection(); Connection b = pool.getConnection()) {
                if (session(a) == session(b)) same.incrementAndGet();
            }
            } catch (Exception e) {
                broken++;
                if (firstBroken == null) firstBroken = "trial " + i + " " + String.valueOf(e.getMessage()).lines().findFirst().orElse("");
            }
        }
        System.out.println("RESULT " + args[0] + " trials=" + i + " twoBorrowersGotTheSameSession=" + same + " closeThrew=" + threw + " trialsThatThrew=" + broken + " first=" + firstBroken);
        System.exit(0);
    }

    static void await(CyclicBarrier b) {
        try { b.await(); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static int session(Connection c) throws Exception {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select session_id()")) {
            r.next();
            return r.getInt(1);
        }
    }
}
