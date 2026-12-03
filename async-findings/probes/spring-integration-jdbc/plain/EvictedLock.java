import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.Lock;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcConnectionPool;
import org.springframework.core.io.ClassPathResource;
import org.springframework.integration.jdbc.lock.DefaultLockRepository;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;

/**
 * No race and no async-test-lib: the steps in order. A component keeps the Lock it obtained, the
 * registry's cache is cleaned before it first locks, and another component obtains the same key.
 * Two threads then ask for the lock. Modes: "cleanup", "no-cleanup" (control).
 */
public class EvictedLock {
    static JdbcLockRegistry node(DataSource database) {
        DefaultLockRepository repository = new DefaultLockRepository(database);
        repository.setTransactionManager(new JdbcTransactionManager(database));
        repository.afterPropertiesSet();
        repository.afterSingletonsInstantiated();
        repository.start();
        return new JdbcLockRegistry(repository, Duration.ofSeconds(60));
    }

    public static void main(String[] args) throws Exception {
        JdbcConnectionPool database = JdbcConnectionPool.create("jdbc:h2:mem:evicted;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/integration/jdbc/schema-h2.sql")).execute(database);
        JdbcLockRegistry thisNode = node(database), otherNode = node(database);
        ExecutorService one = Executors.newSingleThreadExecutor(), two = Executors.newSingleThreadExecutor(),
                three = Executors.newSingleThreadExecutor();

        Lock kept = thisNode.obtain("invoice-7");
        if (args[0].equals("cleanup")) thisNode.expireUnusedOlderThan(0);
        Lock fresh = thisNode.obtain("invoice-7");
        Lock remote = otherNode.obtain("invoice-7");

        boolean a = CompletableFuture.supplyAsync(fresh::tryLock, one).get();
        boolean b = CompletableFuture.supplyAsync(kept::tryLock, two).get();
        boolean c = CompletableFuture.supplyAsync(remote::tryLock, three).get();
        System.out.println("RESULT " + args[0] + " sameObject=" + (kept == fresh) + " threadOneHolds=" + a + " threadTwoHolds=" + b
                + " otherNodeHolds=" + c);
        if (b && kept != fresh) {
            CompletableFuture.runAsync(kept::unlock, two).get();
            boolean taken = CompletableFuture.supplyAsync(remote::tryLock, three).get();
            System.out.println("RESULT " + args[0] + " afterThreadTwoUnlocks otherNodeHolds=" + taken + " whileThreadOneStillHolds=" + a);
        }
        System.exit(0);
    }
}
