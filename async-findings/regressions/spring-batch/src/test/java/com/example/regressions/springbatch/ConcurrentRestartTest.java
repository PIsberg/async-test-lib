package com.example.regressions.springbatch;

// caught-by #1899: SPEC RunOutcomes.assertRunAtMostOnce

import com.zaxxer.hikari.HikariDataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecutionException;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.configuration.support.MapJobRegistry;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.support.TaskExecutorJobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.RunOutcomes;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.regressions.springbatch.Runs.causeChain;
import static com.example.regressions.springbatch.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Batch 6.1.0 with a JDBC job repository on PostgreSQL: two concurrent restarts of a failed
 * job instance both run it to completion (async-findings report 61, #1899, upstream
 * spring-batch#5397). {@code TaskExecutorJobLauncher.createJobExecution} checks the last execution
 * outside any transaction and inserts the new one without looking again; in 5.2.6 the check and the
 * insert were one {@code SERIALIZABLE} method and the loser was refused. The report measured 36 to
 * 50 of 50 instances completed twice on 6.0.0 to 6.1.0, and 0 of 150 on 5.2.6.
 *
 * <p>Two workers per round on a job instance of their own: its first run fails, then both start it
 * again with the same identifying parameter after a rendezvous. The invariant is that one restart
 * is refused and the step runs to completion exactly once. {@link RunOutcomes#assertRunAtMostOnce()}
 * checks the runs, with each restart as a submission and each completed step as a run (#1939); it
 * reports the usual failing round, where both restarts are accepted and both run the step. A
 * restart that reaches the step after the other completed it skips the step, so the step ran once
 * and that check passes; the test also fails that round, because 5.2.6 refused the second restart. The twin is the same
 * workload with the two restarts serialized by a lock in the application, as a single launcher
 * would: one completes, the other is refused with {@code JobInstanceAlreadyCompleteException}.
 *
 * <p>PostgreSQL runs from the zonky binaries on the test classpath (no Docker, no download), with
 * its files under {@code target/}.
 */
class ConcurrentRestartTest {

    private static final int ROUNDS = 30;

    private static EmbeddedPostgres postgres;
    private static HikariDataSource database;
    private static JobRepository repository;
    private static JdbcTransactionManager transactions;
    private static TaskExecutorJobOperator operator;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder()
                .setOverrideWorkingDirectory(new File("target/embedded-pg"))
                .setDataDirectory(new File("target/embedded-pg-data"))
                .setCleanDataDirectory(true)
                .start();
        // A pool: the embedded server on Windows takes about 100 ms per new connection, and a job
        // start opens several. Ten connections are enough for the two workers of a round.
        database = new HikariDataSource();
        database.setJdbcUrl(postgres.getJdbcUrl("postgres", "postgres"));
        database.setMaximumPoolSize(10);
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql"))
                .execute(database);
        transactions = new JdbcTransactionManager(database);
        JdbcJobRepositoryFactoryBean factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(database);
        factory.setTransactionManager(transactions);
        factory.afterPropertiesSet();
        repository = factory.getObject();
        operator = new TaskExecutorJobOperator();
        operator.setJobRepository(repository);
        operator.setJobRegistry(new MapJobRegistry());
        operator.afterPropertiesSet();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (database != null) {
            database.close();
        }
        if (postgres != null) {
            postgres.close();
        }
    }

    /** One job; its step fails the first time it runs for a key and records every completion as a run. */
    private static final class Settlement {
        final Set<Long> failedOnce = ConcurrentHashMap.newKeySet();
        final RunOutcomes outcomes = new RunOutcomes();
        final Set<Long> accepted = ConcurrentHashMap.newKeySet();
        final Set<Long> acceptedTwice = ConcurrentHashMap.newKeySet();
        final Job job;

        Settlement(String name) {
            job = new JobBuilder(name, repository).start(new StepBuilder("pay", repository).tasklet((contribution, context) -> {
                long key = (Long) context.getStepContext().getJobParameters().get("batch");
                if (failedOnce.add(key)) {
                    throw new IllegalStateException("first attempt fails");
                }
                Thread.sleep(20);
                outcomes.recordRun(key);
                return RepeatStatus.FINISHED;
            }, transactions).build()).build();
        }

        static JobParameters parameters(long key) {
            return new JobParametersBuilder().addLong("batch", key).toJobParameters();
        }
    }

    private static void run(String name, ReentrantLock serializer) throws Throwable {
        Settlement settlement = new Settlement(name);
        AtomicInteger bodies = new AtomicInteger();
        Map<Long, Boolean> failedFirst = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            long key = body / 2;
            failedFirst.computeIfAbsent(key, k -> {
                try {
                    operator.start(settlement.job, Settlement.parameters(k)); // fails in its step
                } catch (JobExecutionException e) {
                    throw new IllegalStateException(e);
                }
                return Boolean.TRUE;
            });
            AsyncTestContext.rendezvous(); // the instance has failed once
            if (serializer != null) {
                serializer.lock();
            }
            try {
                operator.start(settlement.job, Settlement.parameters(key));
                settlement.outcomes.recordSubmission(key, true);
                if (!settlement.accepted.add(key)) {
                    settlement.acceptedTwice.add(key);
                }
            } catch (JobInstanceAlreadyCompleteException refused) {
                settlement.outcomes.recordSubmission(key, false);
            } catch (JobExecutionException | DataAccessException refused) {
                if (serializer != null) {
                    throw refused; // serialized, the only documented refusal is the completed instance
                }
                settlement.outcomes.recordSubmission(key, false);
            } finally {
                if (serializer != null) {
                    serializer.unlock();
                }
            }
            AsyncTestContext.rendezvous(); // both restarts have returned
            if (body % 2 == 0) {
                // Usually both accepted restarts run the step, which this reports.
                settlement.outcomes.assertRunAtMostOnce();
                // A restart that reaches the step after the other completed it skips it, so the step
                // ran once and the check above passes; 5.2.6 refused that restart instead.
                if (settlement.acceptedTwice.contains(key)) {
                    throw new AssertionError("both concurrent restarts of failed job instance " + key
                            + " were accepted; its step ran to completion once");
                }
            }
        });
    }

    @Test
    void twoConcurrentRestartsOfAFailedJobBothRunIt() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("settle", null));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("ids ran more than once") || chain.contains("were accepted"), chain);
    }

    @Test
    void serializedRestartsRunTheJobOnceAndRefuseTheOther() throws Throwable {
        run("settle-serialized", new ReentrantLock());
    }
}
