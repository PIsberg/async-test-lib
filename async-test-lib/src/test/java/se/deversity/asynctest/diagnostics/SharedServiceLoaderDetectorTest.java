package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.nio.file.spi.FileSystemProvider;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One {@link ServiceLoader} used by several threads, and the uses that are fine (#2235). */
class SharedServiceLoaderDetectorTest {

    private final SharedServiceLoaderDetector detector = new SharedServiceLoaderDetector();

    private static ServiceLoader<FileSystemProvider> loader() {
        return ServiceLoader.load(FileSystemProvider.class);
    }

    private static void onTwoThreads(Runnable use) throws InterruptedException {
        Thread first = new Thread(use, "loader-user-1");
        Thread second = new Thread(use, "loader-user-2");
        first.start();
        second.start();
        first.join();
        second.join();
    }

    @Test
    void aLoaderUsedByTwoThreadsIsReported() throws InterruptedException {
        ServiceLoader<FileSystemProvider> shared = loader();
        onTwoThreads(() -> detector.recordAccess(shared, "providers", "iterator"));

        SharedServiceLoaderDetector.Report report = detector.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        var v = report.structuredViolations.get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("providers", v.attributes().get("loader"));
        assertEquals("iterator", v.attributes().get("operations"));
        assertEquals(2, v.attributes().get("threadCount"));
        assertTrue(report.toString().contains("List.copyOf"), "the report names the fix: " + report);
    }

    @Test
    void theOperationsAreListedOnceEach() throws InterruptedException {
        ServiceLoader<FileSystemProvider> shared = loader();
        onTwoThreads(() -> {
            detector.recordAccess(shared, null, "stream");
            detector.recordAccess(shared, null, "reload");
            detector.recordAccess(shared, null, null);
        });

        assertEquals("reload/stream",
                detector.analyze().structuredViolations.get(0).attributes().get("operations"));
    }

    @Test
    void aLoaderPerThreadIsSilent() throws InterruptedException {
        onTwoThreads(() -> {
            ServiceLoader<FileSystemProvider> own = loader();
            detector.recordAccess(own, "providers", "iterator");
            detector.recordAccess(own, "providers", "findFirst");
        });

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void aLoaderUsedUnderItsMonitorIsSilent() throws InterruptedException {
        ServiceLoader<FileSystemProvider> shared = loader();
        onTwoThreads(() -> {
            synchronized (shared) {
                detector.recordAccess(shared, "providers", "iterator");
            }
        });

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    @Test
    void nullsAreIgnored() {
        detector.recordAccess(null, null, null);

        assertFalse(detector.analyze().hasIssues());
        assertFalse(detector.analyze().toString().isBlank());
    }
}
