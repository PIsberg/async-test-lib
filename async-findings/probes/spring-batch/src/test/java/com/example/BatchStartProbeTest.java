package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import se.deversity.asynctest.AsyncTest;

/**
 * Spring Batch over a JDBC job repository on H2. In every round eight threads start the same job with
 * the same identifying parameter. On odd keys the instance already exists and has failed once, so the
 * eight are racing to restart it. The step of one key must run to completion exactly once and never
 * twice at the same time.
 */
class BatchStartProbeTest {
    static final int THREADS = 8, ROUNDS = 100;
    static JobOperator operator;
    static Job job;
    static volatile boolean failing;
    static final AtomicInteger bodies = new AtomicInteger(), refused = new AtomicInteger();
    static final Map<Long, AtomicInteger> running = new ConcurrentHashMap<>(), completed = new ConcurrentHashMap<>();
    static final AtomicInteger overlapFresh = new AtomicInteger(), overlapRestart = new AtomicInteger();
    static final Map<String, Integer> refusals = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        JdbcConnectionPool database = JdbcConnectionPool.create("jdbc:h2:mem:batch;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa", "");
        database.setMaxConnections(60);
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-h2.sql")).execute(database);
        JdbcTransactionManager transactions = new JdbcTransactionManager(database);
        JdbcJobRepositoryFactoryBean factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(database);
        factory.setTransactionManager(transactions);
        factory.afterPropertiesSet();
        JobRepository repository = factory.getObject();
        TaskExecutorJobOperator launcher = new TaskExecutorJobOperator();
        launcher.setJobRepository(repository);
        launcher.setJobRegistry(new MapJobRegistry());
        launcher.afterPropertiesSet();
        operator = launcher;
        job = new JobBuilder("settle", repository).start(new StepBuilder("pay", repository).tasklet((contribution, context) -> {
            long key = (Long) context.getStepContext().getJobParameters().get("batch");
            if (failing) throw new IllegalStateException("first attempt fails");
            if (running.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet() > 1) {
                (key % 2 == 0 ? overlapFresh : overlapRestart).incrementAndGet();
            }
            Thread.sleep(20);
            running.get(key).decrementAndGet();
            completed.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            return RepeatStatus.FINISHED;
        }, transactions).build()).build();
        failing = true;
        for (long key = 1; key < ROUNDS; key += 2) operator.start(job, parameters(key));
        failing = false;
    }

    static JobParameters parameters(long key) {
        return new JobParametersBuilder().addLong("batch", key).toJobParameters();
    }

    @AsyncTest(threads = THREADS, invocations = ROUNDS, detectAll = true, timeoutMs = 300000)
    void startTheSameBatch() {
        long key = bodies.getAndIncrement() / THREADS;
        try {
            operator.start(job, parameters(key));
        } catch (Exception e) {
            refused.incrementAndGet();
            refusals.merge(e.getClass().getSimpleName(), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() {
        long[] twice = new long[2], never = new long[2];
        for (long key = 0; key < ROUNDS; key++) {
            int times = completed.containsKey(key) ? completed.get(key).get() : 0;
            if (times > 1) twice[(int) (key % 2)]++;
            if (times == 0) never[(int) (key % 2)]++;
        }
        System.out.println("PROBE batch bodies=" + bodies + " refused=" + refused + " freshKeys completedTwice=" + twice[0] + " never=" + never[0]
                + " ranTwiceAtOnce=" + overlapFresh + " | restartKeys completedTwice=" + twice[1] + " never=" + never[1]
                + " ranTwiceAtOnce=" + overlapRestart + " refusals=" + refusals);
        assertEquals(0, twice[0] + twice[1], "a batch was paid twice");
    }
}
