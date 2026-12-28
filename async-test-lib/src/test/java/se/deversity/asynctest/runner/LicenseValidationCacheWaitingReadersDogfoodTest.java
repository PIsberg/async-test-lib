package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;
import se.deversity.asynctest.ConcurrencyTestFor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dogfoods {@link LicenseValidationCache}'s readers while there is no record for them to read yet.
 *
 * <p>{@link LicenseValidationCacheDogfoodTest} reads a record its own thread has just written, so its
 * reads succeed at the first attempt almost always, and the retry a reader needs when it meets a writer
 * (#928) did not run: 23 of the class's 42 mutants were never reached, the whole retry among them, and
 * the test fell below its floor in {@code .github/concurrency-kill-floors.txt} when that code was added
 * (#2316). Here the readers ask first. In every other round the record's path cannot be read at all
 * before it is missing, the two states a replace passes through on Windows, staged so that the test
 * says the same on every platform.
 */
@ConcurrencyTestFor(LicenseValidationCache.class)
class LicenseValidationCacheWaitingReadersDogfoodTest {

    private static final long WRITTEN_AFTER_MS = 20;

    /**
     * A reader's last two attempts come 127 and 255 ms after it asked, or later. A record in place within
     * this time is there for both, so "no" is wrong; one written later, by a writer the machine kept
     * waiting, proves nothing about the reader.
     */
    private static final long FOUND_IF_WRITTEN_WITHIN_MS = 100;

    @TempDir
    Path cacheDir;

    private String savedDir;
    private String savedTtl;

    private int round;
    private final AtomicInteger judged = new AtomicInteger();
    private volatile String hash = "";
    private volatile AtomicInteger arrivals = new AtomicInteger();
    private volatile CountDownLatch written = new CountDownLatch(1);
    private volatile long writtenAt;

    @BeforeEach
    void pointTheCacheAtAnEmptyDirectory() {
        savedDir = System.getProperty("license.cache.dir");
        savedTtl = System.getProperty("license.cache.ttl.hours");
        System.setProperty("license.cache.dir", cacheDir.toString());
        System.setProperty("license.cache.ttl.hours", "24");
    }

    @AfterEach
    void restore() {
        restore("license.cache.dir", savedDir);
        restore("license.cache.ttl.hours", savedTtl);
    }

    @BeforeEachInvocation
    void aLicenceNobodyHasValidatedYet() throws Exception {
        round++;
        hash = LicenseValidationCache.hash("first-writer-" + round);
        arrivals = new AtomicInteger();
        written = new CountDownLatch(1);
        if (round % 2 == 0) {
            Files.createDirectory(recordFile());
        }
    }

    @AsyncTest(threads = 8, invocations = 20, licenseMockMode = true, timeoutMs = 60_000, detectAll = true)
    void readersThatAskBeforeTheFirstWriterFindItsRecord() throws Exception {
        int arrival = arrivals.getAndIncrement();
        if (arrival == 0) {
            Thread.sleep(WRITTEN_AFTER_MS);
            Files.deleteIfExists(recordFile());
            LicenseValidationCache.record(hash);
            writtenAt = System.nanoTime();
            written.countDown();
            return;
        }
        long askedAt = System.nanoTime();
        boolean found = arrival % 2 == 0 ? LicenseValidationCache.isFresh(hash) : LicenseValidationCache.hasRecord(hash);
        assertTrue(written.await(30, TimeUnit.SECONDS), "the round's writer never finished");
        long writtenAfterMs = TimeUnit.NANOSECONDS.toMillis(writtenAt - askedAt);
        if (writtenAfterMs < FOUND_IF_WRITTEN_WITHIN_MS) {
            judged.incrementAndGet();
            assertTrue(found, (arrival % 2 == 0 ? "isFresh" : "hasRecord") + " answered no, and the record was in place "
                    + writtenAfterMs + " ms after it asked, well within the time it waits for one");
        }
    }

    @AfterEach
    void someReaderWasJudged() {
        assertTrue(round < 20 || judged.get() > 0,
                "no writer finished within " + FOUND_IF_WRITTEN_WITHIN_MS + " ms in 20 rounds, so no answer was checked");
    }

    @AsyncTest(threads = 8, invocations = 3, licenseMockMode = true, timeoutMs = 60_000, detectAll = true)
    void aRecordAnswersForItsOwnLicenceOnly() {
        String recorded = LicenseValidationCache.hash("recorded");
        String other = LicenseValidationCache.hash("never-recorded");
        LicenseValidationCache.record(recorded);

        assertTrue(LicenseValidationCache.hasRecord(recorded), "a record this thread just wrote");
        assertFalse(LicenseValidationCache.isFresh(other), "a configuration nobody validated skipped its online validation");
        assertFalse(LicenseValidationCache.hasRecord(other), "a configuration nobody validated was let into the outage grace");
    }

    @AsyncTest(threads = 8, invocations = 3, licenseMockMode = true, timeoutMs = 60_000, detectAll = true)
    void anInterruptedReaderStillAnswersAndKeepsItsInterrupt() {
        Thread.currentThread().interrupt();

        boolean found = LicenseValidationCache.hasRecord(LicenseValidationCache.hash("never-recorded"));

        assertTrue(Thread.interrupted(), "waiting for a record swallowed the interrupt of the thread that asked");
        assertFalse(found, "an interrupt is not a record");
    }

    private Path recordFile() {
        return cacheDir.resolve("validation-" + hash + ".ok");
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
