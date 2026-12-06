package com.example.regressions.rdf4jmilestone;

import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.FailOn;

/**
 * Shared settings for the tests that pin one async-findings defect each (label {@code async-finding}).
 * Each test runs the buggy library under {@link se.deversity.asynctest.AsyncTestRunner}, asserts the
 * failure its report describes, and has a twin that stays green, so it cannot pass on a run that
 * never reached the defect.
 */
final class Runs {

    /** Attempts before a transaction that keeps throwing is reported instead of retried. */
    private static final int ATTEMPTS = 10_000;

    private Runs() { /* static helpers */ }

    /** Platform workers, every detector on, findings reported and never fatal. */
    static AsyncTestConfig.Builder config(int threads, int invocations) {
        return AsyncTestConfig.builder().threads(threads).invocations(invocations)
                .useVirtualThreads(false).timeoutMs(240_000).licenseMockMode(true)
                .failOn(FailOn.NONE).detectAll(true);
    }

    /** The work of one transaction. */
    interface Work {
        void run(RepositoryConnection connection) throws Exception;
    }

    /**
     * Runs {@code work} in a transaction at {@code level} until a commit returns, as an application
     * does: a transaction that throws, a {@code SERIALIZABLE} conflict for one, is rolled back and
     * run again.
     */
    static void commit(SailRepository repository, IsolationLevel level, Work work) throws InterruptedException {
        RuntimeException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try (RepositoryConnection connection = repository.getConnection()) {
                connection.begin(level);
                try {
                    work.run(connection);
                    connection.commit();
                    return;
                } catch (Exception e) {
                    if (connection.isActive()) {
                        connection.rollback();
                    }
                    last = e instanceof RuntimeException r ? r : new IllegalStateException(e);
                }
            }
            Thread.sleep(attempt % 3);
        }
        throw new IllegalStateException("no commit in " + ATTEMPTS + " attempts", last);
    }

    /** Every throwable in the cause chain, one per line, so an assertion can search all of them. */
    static String causeChain(Throwable thrown) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t).append('\n');
            for (Throwable s : t.getSuppressed()) {
                all.append(causeChain(s));
            }
        }
        return all.toString();
    }
}
