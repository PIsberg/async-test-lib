import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcConnectionPool;
import org.springframework.core.io.ClassPathResource;
import org.springframework.integration.jdbc.lock.DefaultLockRepository;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;

/**
 * Another node holds the lock; a thread waiting in tryLock(30 s) is interrupted. Lock.tryLock must
 * then throw InterruptedException. Prints what came out and whether the interrupt flag survived.
 */
public class InterruptedWait {
    static JdbcLockRegistry node(DataSource database) {
        DefaultLockRepository repository = new DefaultLockRepository(database);
        repository.setTransactionManager(new JdbcTransactionManager(database));
        repository.afterPropertiesSet();
        repository.afterSingletonsInstantiated();
        repository.start();
        return new JdbcLockRegistry(repository, Duration.ofSeconds(60));
    }

    public static void main(String[] args) throws Exception {
        JdbcConnectionPool database = JdbcConnectionPool.create("jdbc:h2:mem:wait;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/integration/jdbc/schema-h2.sql")).execute(database);
        node(database).obtain("invoice-7").tryLock();
        Lock waiting = node(database).obtain("invoice-7");
        Thread waiter = new Thread(() -> {
            try {
                System.out.println("RESULT tryLock returned " + waiting.tryLock(30, TimeUnit.SECONDS));
            } catch (Exception e) {
                System.out.println("RESULT tryLock threw " + e.getClass().getSimpleName() + " cause="
                        + (e.getCause() == null ? null : e.getCause().getClass().getSimpleName())
                        + " interruptFlag=" + Thread.currentThread().isInterrupted());
            }
        });
        waiter.start();
        Thread.sleep(500);
        waiter.interrupt();
        waiter.join();
        System.exit(0);
    }
}
