package com.example.regressions.integrationjdbc;

import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.FailOn;

/**
 * Shared settings for the tests that pin one async-findings defect each (label {@code async-finding}).
 * Each test runs the buggy library under {@link se.deversity.asynctest.AsyncTestRunner}, asserts the
 * failure its report describes, and has a twin that stays green, so it cannot pass on a run that
 * never reached the defect.
 */
final class Runs {

    private Runs() { /* static helpers */ }

    /** Platform workers, every detector on, findings reported and never fatal. */
    static AsyncTestConfig.Builder config(int threads, int invocations) {
        return AsyncTestConfig.builder().threads(threads).invocations(invocations)
                .useVirtualThreads(false).timeoutMs(240_000).licenseMockMode(true)
                .failOn(FailOn.NONE).detectAll(true);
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
