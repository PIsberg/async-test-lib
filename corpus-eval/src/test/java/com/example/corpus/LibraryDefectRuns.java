package com.example.corpus;

import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.report.Violation;

import java.util.List;

/**
 * Shared settings and readers for the tests that pin one async-findings defect each (label
 * {@code async-finding} on GitHub). Each such test runs the buggy library under
 * {@link se.deversity.asynctest.AsyncTestRunner} and asserts the failure the report describes,
 * beside a twin that stays green, so the test cannot pass on a run that never raced.
 */
final class LibraryDefectRuns {

    private LibraryDefectRuns() { /* static helpers */ }

    /**
     * Platform workers, every detector on (the builder alone starts from deadlock
     * detection only), findings reported and
     * never fatal, so a test can assert either the body's failure or a detector's finding.
     */
    static AsyncTestConfig.Builder config(int threads, int invocations) {
        return AsyncTestConfig.builder().threads(threads).invocations(invocations)
                .useVirtualThreads(false).timeoutMs(120_000).licenseMockMode(true)
                .failOn(FailOn.NONE).detectAll(true);
    }

    /** Every throwable in the cause chain, one per line, so an assertion can search all of them. */
    static String causeChain(Throwable thrown) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t).append('\n');
        }
        return all.toString();
    }

    /** The interrupt-handling findings (InterruptMonitor and InterruptSwallowingDetector). */
    static List<Violation> interruptFindings(AsyncFindings findings) {
        return findings.violations().stream()
                .filter(v -> v.detector().toLowerCase(java.util.Locale.ROOT).contains("interrupt"))
                .toList();
    }

    /**
     * Every finding, from any detector, whose message, sites or attributes contain {@code text},
     * such as a class or field name: detectors put what they saw in one of the three.
     */
    static List<Violation> findingsNaming(AsyncFindings findings, String text) {
        return findings.violations().stream()
                .filter(v -> String.valueOf(v).contains(text)) // message, sites and attributes
                .toList();
    }

    /**
     * Whether any interrupt finding names {@code site}, a class and method such as {@code Foo.bar}.
     * The message is the report's heading; the sites are in its {@code report} attribute.
     */
    static boolean interruptFindingNames(AsyncFindings findings, String site) {
        return interruptFindings(findings).stream()
                .anyMatch(v -> v.message().contains(site) || String.valueOf(v.attributes().get("report")).contains(site));
    }
}
