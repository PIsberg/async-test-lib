import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;

/**
 * A job fails once. Two threads then start it again with the same identifying parameter at the same
 * moment. Counts how often the step ran to completion. No async-test-lib, no agent.
 *
 * Arguments: "together" or "one-after-the-other" (control), then "h2" (default), "hsqldb", "derby" or "postgres" (embedded, Windows binaries).
 */
public class RestartTwice {
    static final Map<Long, AtomicInteger> completed = new ConcurrentHashMap<>();
    static volatile boolean failing;

    public static void main(String[] args) throws Exception {
        boolean together = args[0].equals("together");
        String vendor = args.length > 1 ? args[1] : "h2";
        javax.sql.DataSource database = switch (vendor) {
            case "hsqldb" -> new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.hsqldb.jdbc.JDBCDriver(), "jdbc:hsqldb:mem:batch", "sa", "");
            case "postgres" -> io.zonky.test.db.postgres.embedded.EmbeddedPostgres.start().getPostgresDatabase();
            case "derby" -> new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.apache.derby.jdbc.EmbeddedDriver(), "jdbc:derby:memory:batch;create=true");
            default -> JdbcConnectionPool.create("jdbc:h2:mem:batch;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa", "");
        };
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-" + (vendor.equals("postgres") ? "postgresql" : vendor) + ".sql")).execute(database);
        JdbcTransactionManager transactions = new JdbcTransactionManager(database);
        JdbcJobRepositoryFactoryBean factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(database);
        factory.setTransactionManager(transactions);
        factory.afterPropertiesSet();
        JobRepository repository = factory.getObject();
        TaskExecutorJobOperator operator = new TaskExecutorJobOperator();
        operator.setJobRepository(repository);
        operator.setJobRegistry(new MapJobRegistry());
        operator.afterPropertiesSet();
        Job job = new JobBuilder("settle", repository).start(new StepBuilder("pay", repository).tasklet((contribution, context) -> {
            if (failing) throw new IllegalStateException("first attempt fails");
            Thread.sleep(20);
            completed.computeIfAbsent((Long) context.getStepContext().getJobParameters().get("batch"), k -> new AtomicInteger()).incrementAndGet();
            return RepeatStatus.FINISHED;
        }, transactions).build()).build();

        int trials = 50, paidTwice = 0;
        Map<String, Integer> refusals = new ConcurrentHashMap<>();
        for (long key = 0; key < trials; key++) {
            JobParameters parameters = new JobParametersBuilder().addLong("batch", key).toJobParameters();
            failing = true;
            operator.start(job, parameters);
            failing = false;
            CyclicBarrier barrier = new CyclicBarrier(2);
            Runnable start = () -> {
                try {
                    if (together) barrier.await();
                    operator.start(job, parameters);
                } catch (Exception e) {
                    refusals.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                }
            };
            Thread a = new Thread(start), b = new Thread(start);
            a.start();
            if (!together) a.join();
            b.start();
            a.join();
            b.join();
            if (completed.getOrDefault(key, new AtomicInteger()).get() > 1) paidTwice++;
        }
        System.out.println("RESULT " + vendor + " " + args[0] + " failedJobs=" + trials + " completedTwice=" + paidTwice + " refusals=" + refusals);
        System.exit(0);
    }
}
