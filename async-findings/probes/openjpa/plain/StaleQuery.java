import com.example.model.Counter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import java.sql.DriverManager;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One thread commits twenty increments while another keeps running the same query. When both have
 * finished and nothing is writing any more, a fresh entity manager runs the query again and the
 * answer is compared with the row read through plain JDBC. No async-test-lib, no agent.
 *
 * Build the probe first: the class path is its runtime class path plus target/classes (enhanced entities).
 * Arguments: mode and number of trials.
 * Modes: "query-cache" (data cache and query cache on), "data-cache" (query cache off),
 * "no-cache", "sequential" (both caches on, the query only before and after the commits).
 */
public class StaleQuery {
    static final String URL = "jdbc:h2:mem:stale;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";

    static long query(EntityManagerFactory factory, long id) {
        try (EntityManager em = factory.createEntityManager()) {
            return em.createQuery("select c.total from Counter c where c.id = :id", Long.class).setParameter("id", id).getSingleResult();
        }
    }

    static long row(long id) throws Exception {
        try (var c = DriverManager.getConnection(URL, "", ""); var s = c.createStatement();
                var r = s.executeQuery("select total from Counter where id = " + id)) {
            r.next();
            return r.getLong(1);
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        int trials = Integer.parseInt(args[1]);
        var factory = Persistence.createEntityManagerFactory("probe", Map.of(
                "jakarta.persistence.jdbc.url", URL,
                "openjpa.DataCache", String.valueOf(!mode.equals("no-cache")),
                "openjpa.QueryCache", String.valueOf(mode.equals("query-cache") || mode.equals("sequential"))));
        int staleAfterQuiet = 0;
        String first = "";
        for (long id = 1; id <= trials; id++) {
            try (EntityManager em = factory.createEntityManager()) {
                em.getTransaction().begin();
                em.persist(new Counter(id));
                em.getTransaction().commit();
            }
            long key = id;
            AtomicBoolean done = new AtomicBoolean();
            Thread reader = new Thread(() -> {
                do {
                    query(factory, key);
                } while (!done.get() && !mode.equals("sequential"));
            });
            reader.start();
            if (mode.equals("sequential")) reader.join();
            else Thread.sleep(2);
            for (int i = 0; i < 20; i++) {   // every commit empties the cached result, so the reader queries the database again
                try (EntityManager em = factory.createEntityManager()) {
                    em.getTransaction().begin();
                    em.find(Counter.class, id).add();
                    em.getTransaction().commit();
                }
                Thread.sleep(ThreadLocalRandom.current().nextInt(3));
            }
            Thread.sleep(2);
            done.set(true);
            reader.join();
            Thread.sleep(20);
            long cached = query(factory, id), real = row(id), again = query(factory, id);
            if (cached < real && again < real) {
                staleAfterQuiet++;
                if (first.isEmpty()) first = " first: trial " + id + " row=" + real + " query=" + cached;
            }
        }
        System.out.println("RESULT " + mode + " trials=" + trials + " queryStillStaleWithNoWriterLeft=" + staleAfterQuiet + first);
        factory.close();
        System.exit(0);
    }
}
