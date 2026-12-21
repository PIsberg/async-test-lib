package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarFile;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.DetectorTrust;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a woven {@code ZipFile} or {@code RandomAccessFile} call tells {@code CONCURRENT_CLOSE_RACE} (#2180, #2206). Each step runs on
 * its own thread working for one run, joined before the next starts, so the order the detector
 * sees is the order written here.
 */
class AgentCloseHooksTest {

    @TempDir
    Path dir;

    private final AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
            .detectAll(false).detectConcurrentCloseRace(true).build());

    interface Step {
        void run() throws Exception;
    }

    /** Runs {@code step} on a fresh thread working for {@link #run} and waits for it. */
    private void inRun(Step step) throws InterruptedException {
        inRun(run, step);
    }

    private static void inRun(AsyncTestContext run, Step step) throws InterruptedException {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            AsyncTestContext.install(run);
            try {
                step.run();
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - handed back to the test thread
                failed.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private Path zip() throws IOException {
        Path file = dir.resolve("fixture.zip");
        try (OutputStream out = Files.newOutputStream(file);
             ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("a.txt"));
            zip.write("a".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }

    private List<Object> issues() {
        return issues(run);
    }

    private static List<Object> issues(AsyncTestContext run) {
        return run.concurrentCloseRaceDetector.analyze().structuredViolations.stream()
                .map(v -> v.attributes().get("issue"))
                .toList();
    }

    @Test
    void anOperationAfterAnotherThreadsCloseIsAUseAfterClose() throws Exception {
        try (ZipFile zip = new ZipFile(zip().toFile())) {
            inRun(() -> assertNotNull(AgentCloseHooks.zipGetEntry(zip, "a.txt")));
            inRun(() -> AgentCloseHooks.zipClose(zip));
            inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.zipSize(zip),
                    "the JDK refuses an operation on a closed zip; the hook hands that on"));
        }
        assertEquals(List.of("useAfterClose"), issues());
    }

    @Test
    void closesOnSeveralThreadsAreNotADoubleClose() throws Exception {
        ZipFile zip = new ZipFile(zip().toFile());
        inRun(() -> {
            try (InputStream in = AgentCloseHooks.zipGetInputStream(zip, zip.getEntry("a.txt"))) {
                assertEquals('a', in.read());
            }
            assertEquals("a.txt", AgentCloseHooks.zipEntries(zip).nextElement().getName());
            assertEquals(1L, AgentCloseHooks.zipStream(zip).count());
            assertNull(AgentCloseHooks.zipGetComment(zip));
        });
        inRun(() -> AgentCloseHooks.zipClose(zip));
        inRun(() -> AgentCloseHooks.zipClose(zip));
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(),
                "a ZipFile's close is idempotent by contract, so a second one tears nothing down");
    }

    @Test
    void anOperationThatThrowsStillEndsItsBracket() throws Exception {
        ZipFile zip = new ZipFile(zip().toFile());
        inRun(() -> AgentCloseHooks.zipClose(zip));
        inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.zipGetEntry(zip, "a.txt")));
        inRun(() -> AgentCloseHooks.zipClose(zip));
        assertEquals(List.of("useAfterClose"), issues(),
                "an operation left open would make the last close a use during close as well");
    }

    @Test
    void aJarFileReachesTheSameHooks() throws Exception {
        try (JarFile jar = new JarFile(zip().toFile())) {
            inRun(() -> AgentCloseHooks.zipClose(jar));
            inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.jarGetManifest(jar)));
            inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.jarGetJarEntry(jar, "a.txt")));
        }
        assertEquals(List.of("useAfterClose"), issues());
    }

    interface FileStep {
        void on(RandomAccessFile file) throws IOException;
    }

    /** Every operation hook, in an order an open file holding three longs accepts (#2206). */
    private static final List<FileStep> FILE_OPERATIONS = List.of(
                file -> AgentCloseHooks.rafRead(file),
                file -> AgentCloseHooks.rafRead(file, new byte[1]),
                file -> AgentCloseHooks.rafRead(file, new byte[1], 0, 1),
                file -> AgentCloseHooks.rafReadFully(file, new byte[1]),
                file -> AgentCloseHooks.rafReadFully(file, new byte[1], 0, 1),
                file -> AgentCloseHooks.rafReadInt(file),
                file -> AgentCloseHooks.rafReadLong(file),
                file -> AgentCloseHooks.rafReadUTF(file),
                file -> AgentCloseHooks.rafReadBoolean(file),
                file -> AgentCloseHooks.rafReadByte(file),
                file -> AgentCloseHooks.rafReadUnsignedByte(file),
                file -> AgentCloseHooks.rafReadShort(file),
                file -> AgentCloseHooks.rafReadUnsignedShort(file),
                file -> AgentCloseHooks.rafReadChar(file),
                file -> AgentCloseHooks.rafReadFloat(file),
                file -> AgentCloseHooks.rafReadDouble(file),
                file -> AgentCloseHooks.rafReadLine(file),
                file -> AgentCloseHooks.rafSkipBytes(file, 1),
                file -> AgentCloseHooks.rafWriteBoolean(file, true),
                file -> AgentCloseHooks.rafWriteByte(file, 1),
                file -> AgentCloseHooks.rafWriteShort(file, 1),
                file -> AgentCloseHooks.rafWriteChar(file, 1),
                file -> AgentCloseHooks.rafWriteFloat(file, 1f),
                file -> AgentCloseHooks.rafWriteDouble(file, 1d),
                file -> AgentCloseHooks.rafWriteBytes(file, "a"),
                file -> AgentCloseHooks.rafWriteChars(file, "a"),
                file -> AgentCloseHooks.rafWrite(file, 1),
                file -> AgentCloseHooks.rafWrite(file, new byte[1]),
                file -> AgentCloseHooks.rafWrite(file, new byte[1], 0, 1),
                file -> AgentCloseHooks.rafWriteInt(file, 1),
                file -> AgentCloseHooks.rafWriteLong(file, 1L),
                file -> AgentCloseHooks.rafWriteUTF(file, "a"),
                file -> AgentCloseHooks.rafSeek(file, 1L),
                file -> AgentCloseHooks.rafGetFilePointer(file),
                file -> AgentCloseHooks.rafLength(file),
                file -> AgentCloseHooks.rafSetLength(file, 1L));

    private RandomAccessFile file() throws IOException {
        Path path = Files.createTempFile(dir, "fixture", ".dat");
        Files.write(path, new byte[24]);
        return new RandomAccessFile(path.toFile(), "rw");
    }

    @Test
    void everyFileOperationAfterAnotherThreadsCloseIsAUseAfterClose() throws Exception {
        for (FileStep operation : FILE_OPERATIONS) {
            AsyncTestContext own = new AsyncTestContext(AsyncTestConfig.builder()
                    .detectAll(false).detectConcurrentCloseRace(true).build());
            RandomAccessFile file = file();
            inRun(own, () -> AgentCloseHooks.rafClose(file));
            inRun(own, () -> assertThrows(IOException.class, () -> operation.on(file),
                    "the JDK refuses an operation on a closed file; the hook hands that on"));
            assertEquals(List.of("useAfterClose"), issues(own), "operation " + FILE_OPERATIONS.indexOf(operation));
        }
    }

    @Test
    void fileOperationsBeforeTheCloseAreSilentAndSoIsASecondClose() throws Exception {
        try (RandomAccessFile file = file()) {
            for (FileStep operation : FILE_OPERATIONS) {
                inRun(() -> {
                    file.seek(0);
                    operation.on(file);
                });
            }
            inRun(() -> AgentCloseHooks.rafClose(file));
            inRun(() -> AgentCloseHooks.rafClose(file));
        }
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(),
                "a RandomAccessFile's close is idempotent by contract, so a second one tears nothing down");
    }

    @Test
    void theFileHooksDoWhatTheCallDoes() throws Exception {
        try (RandomAccessFile file = file()) {
            inRun(() -> {
                AgentCloseHooks.rafSetLength(file, 0);
                AgentCloseHooks.rafWriteInt(file, 7);
                AgentCloseHooks.rafWriteLong(file, 8L);
                AgentCloseHooks.rafWriteUTF(file, "nine");
                AgentCloseHooks.rafWrite(file, 10);
                AgentCloseHooks.rafWrite(file, new byte[] {11, 12});
                AgentCloseHooks.rafWrite(file, new byte[] {0, 13, 0}, 1, 1);
                assertEquals(22L, AgentCloseHooks.rafLength(file));
                assertEquals(22L, AgentCloseHooks.rafGetFilePointer(file));
                AgentCloseHooks.rafSeek(file, 0);
                assertEquals(7, AgentCloseHooks.rafReadInt(file));
                assertEquals(8L, AgentCloseHooks.rafReadLong(file));
                assertEquals("nine", AgentCloseHooks.rafReadUTF(file));
                assertEquals(10, AgentCloseHooks.rafRead(file));
                byte[] two = new byte[2];
                AgentCloseHooks.rafReadFully(file, two);
                assertArrayEquals(new byte[] {11, 12}, two);
                assertEquals(1, AgentCloseHooks.rafRead(file, two, 1, 1));
                assertArrayEquals(new byte[] {11, 13}, two);
                assertEquals(-1, AgentCloseHooks.rafRead(file, two));
                AgentCloseHooks.rafSeek(file, 21);
                AgentCloseHooks.rafReadFully(file, two, 0, 1);
                assertArrayEquals(new byte[] {13, 13}, two);
            });
        }
    }

    @Test
    void theOtherPrimitiveAndTextHooksDoWhatTheCallDoes() throws Exception {
        try (RandomAccessFile file = file()) {
            inRun(() -> {
                AgentCloseHooks.rafSetLength(file, 0);
                AgentCloseHooks.rafWriteBoolean(file, true);
                AgentCloseHooks.rafWriteByte(file, -2);
                AgentCloseHooks.rafWriteByte(file, -2);
                AgentCloseHooks.rafWriteShort(file, -3);
                AgentCloseHooks.rafWriteShort(file, -3);
                AgentCloseHooks.rafWriteChar(file, 'c');
                AgentCloseHooks.rafWriteFloat(file, 1.5f);
                AgentCloseHooks.rafWriteDouble(file, 2.5d);
                AgentCloseHooks.rafWriteBytes(file, "line\n");
                AgentCloseHooks.rafWriteChars(file, "xy");
                assertEquals(30L, file.length());
                file.seek(0);
                assertTrue(AgentCloseHooks.rafReadBoolean(file));
                assertEquals((byte) -2, AgentCloseHooks.rafReadByte(file));
                assertEquals(254, AgentCloseHooks.rafReadUnsignedByte(file));
                assertEquals((short) -3, AgentCloseHooks.rafReadShort(file));
                assertEquals(65533, AgentCloseHooks.rafReadUnsignedShort(file));
                assertEquals('c', AgentCloseHooks.rafReadChar(file));
                assertEquals(1.5f, AgentCloseHooks.rafReadFloat(file));
                assertEquals(2.5d, AgentCloseHooks.rafReadDouble(file));
                assertEquals("line", AgentCloseHooks.rafReadLine(file));
                assertEquals(2, AgentCloseHooks.rafSkipBytes(file, 2));
                assertEquals('y', AgentCloseHooks.rafReadChar(file));
                assertNull(AgentCloseHooks.rafReadLine(file), "the end of the file");
            });
        }
    }

    /** One use of a shared {@code Scanner} (#2206), each a woven call. */
    interface ScannerStep {
        Object on(Scanner scanner) throws Exception;
    }

    private static final List<ScannerStep> SCANNER_OPERATIONS = List.of(
            AgentCloseHooks::scannerHasNext,
            AgentCloseHooks::scannerNext,
            AgentCloseHooks::scannerHasNextLine,
            AgentCloseHooks::scannerNextLine,
            AgentCloseHooks::scannerHasNextInt,
            AgentCloseHooks::scannerNextInt,
            AgentCloseHooks::scannerHasNextLong,
            AgentCloseHooks::scannerNextLong);

    private static Scanner scanner() {
        return new Scanner("1 2 3 4 5 6 7 8\n9 10 11 12\n");
    }

    @Test
    void everyScannerOperationAfterAnotherThreadsCloseIsAUseAfterClose() throws Exception {
        for (ScannerStep operation : SCANNER_OPERATIONS) {
            AsyncTestContext own = new AsyncTestContext(AsyncTestConfig.builder()
                    .detectAll(false).detectConcurrentCloseRace(true).build());
            Scanner scanner = scanner();
            inRun(own, () -> AgentCloseHooks.scannerClose(scanner));
            inRun(own, () -> assertThrows(IllegalStateException.class, () -> operation.on(scanner),
                    "the JDK refuses a closed scanner; the hook hands that on"));
            assertEquals(List.of("useAfterClose"), issues(own), "operation " + SCANNER_OPERATIONS.indexOf(operation));
        }
    }

    @Test
    void scannerOperationsBeforeTheCloseAreSilentAndSoIsASecondClose() throws Exception {
        Scanner scanner = scanner();
        for (ScannerStep operation : SCANNER_OPERATIONS) {
            inRun(() -> operation.on(scanner));
        }
        inRun(() -> AgentCloseHooks.scannerClose(scanner));
        inRun(() -> AgentCloseHooks.scannerClose(scanner));
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(),
                "a Scanner's close has no effect once it is closed, so a second one tears nothing down");
    }

    @Test
    void theScannerHooksDoWhatTheCallDoes() throws Exception {
        Scanner scanner = new Scanner("a 2 3 x\nrest\n");
        inRun(() -> {
            assertTrue(AgentCloseHooks.scannerHasNext(scanner));
            assertFalse(AgentCloseHooks.scannerHasNextInt(scanner));
            assertEquals("a", AgentCloseHooks.scannerNext(scanner));
            assertTrue(AgentCloseHooks.scannerHasNextInt(scanner));
            assertEquals(2, AgentCloseHooks.scannerNextInt(scanner));
            assertTrue(AgentCloseHooks.scannerHasNextLong(scanner));
            assertEquals(3L, AgentCloseHooks.scannerNextLong(scanner));
            assertTrue(AgentCloseHooks.scannerHasNextLine(scanner));
            assertEquals(" x", AgentCloseHooks.scannerNextLine(scanner));
            assertEquals("rest", AgentCloseHooks.scannerNextLine(scanner));
            assertFalse(AgentCloseHooks.scannerHasNext(scanner));
            assertFalse(AgentCloseHooks.scannerHasNextLine(scanner));
            assertThrows(java.util.NoSuchElementException.class, () -> AgentCloseHooks.scannerNext(scanner));
            AgentCloseHooks.scannerClose(scanner);
        });
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(), "one thread used and closed it");
    }

    @Test
    void aScannerClosedThroughTheInterfaceIsHeardToo() throws Exception {
        Scanner scanner = scanner();
        inRun(() -> {
            AgentLockHooks.lockOwnerClosing(scanner);
            scanner.close();
        });
        inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.scannerNextLine(scanner)));
        assertEquals(List.of("useAfterClose"), issues());
    }

    @Test
    void aScannerFindingIsGradedObserved() throws Exception {
        Scanner scanner = scanner();
        inRun(() -> AgentCloseHooks.scannerClose(scanner));
        inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.scannerNext(scanner)));
        assertEquals(List.of(DetectorTrust.Evidence.OBSERVED), run.concurrentCloseRaceDetector.analyze()
                .grades().stream().map(GradedFindings.Grade::evidence).toList());
    }

    /** One use of a shared {@code Formatter} (#2206), each a woven call. */
    interface FormatterStep {
        Object on(java.util.Formatter formatter) throws Exception;
    }

    private static final List<FormatterStep> FORMATTER_OPERATIONS = List.of(
            f -> AgentSharedInstanceHooks.format(f, "%d", 1),
            f -> AgentSharedInstanceHooks.format(f, java.util.Locale.ROOT, "%d", 2),
            f -> {
                AgentCloseHooks.formatterFlush(f);
                return null;
            },
            AgentCloseHooks::formatterOut,
            AgentCloseHooks::formatterLocale,
            AgentCloseHooks::formatterToString);

    @Test
    void everyFormatterOperationAfterAnotherThreadsCloseIsAUseAfterClose() throws Exception {
        for (FormatterStep operation : FORMATTER_OPERATIONS) {
            AsyncTestContext own = new AsyncTestContext(AsyncTestConfig.builder()
                    .detectAll(false).detectConcurrentCloseRace(true).build());
            java.util.Formatter formatter = new java.util.Formatter();
            inRun(own, () -> AgentCloseHooks.formatterClose(formatter));
            inRun(own, () -> assertThrows(java.util.FormatterClosedException.class, () -> operation.on(formatter),
                    "the JDK refuses a closed formatter; the hook hands that on"));
            assertEquals(List.of("useAfterClose"), issues(own), "operation " + FORMATTER_OPERATIONS.indexOf(operation));
        }
    }

    @Test
    void formatterOperationsBeforeTheCloseAreSilentAndSoIsASecondClose() throws Exception {
        java.util.Formatter formatter = new java.util.Formatter();
        for (FormatterStep operation : FORMATTER_OPERATIONS) {
            inRun(() -> operation.on(formatter));
        }
        inRun(() -> AgentCloseHooks.formatterClose(formatter));
        inRun(() -> AgentCloseHooks.formatterClose(formatter));
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(),
                "a Formatter's close has no effect once it is closed, so a second one tears nothing down");
    }

    @Test
    void theFormatterHooksDoWhatTheCallDoes() throws Exception {
        StringBuilder out = new StringBuilder();
        java.util.Formatter formatter = new java.util.Formatter(out, java.util.Locale.ROOT);
        inRun(() -> {
            AgentSharedInstanceHooks.format(formatter, "%s-%d", "a", 1);
            assertEquals("a-1", AgentCloseHooks.formatterToString(formatter));
            assertTrue(out == AgentCloseHooks.formatterOut(formatter), "the destination itself");
            assertEquals(java.util.Locale.ROOT, AgentCloseHooks.formatterLocale(formatter));
            AgentCloseHooks.formatterFlush(formatter);
            AgentCloseHooks.formatterClose(formatter);
        });
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(), "one thread used and closed it");
    }

    @Test
    void aFormatterClosedThroughTheInterfaceIsHeardToo() throws Exception {
        java.util.Formatter formatter = new java.util.Formatter();
        inRun(() -> {
            AgentLockHooks.lockOwnerClosing(formatter);
            formatter.close();
        });
        inRun(() -> assertThrows(java.util.FormatterClosedException.class,
                () -> AgentSharedInstanceHooks.format(formatter, "%d", 3)));
        assertEquals(List.of("useAfterClose"), issues());
    }

    @Test
    void aFormatterFindingIsGradedObserved() throws Exception {
        java.util.Formatter formatter = new java.util.Formatter();
        inRun(() -> AgentCloseHooks.formatterClose(formatter));
        inRun(() -> assertThrows(java.util.FormatterClosedException.class, () -> AgentCloseHooks.formatterFlush(formatter)));
        assertEquals(List.of(DetectorTrust.Evidence.OBSERVED), run.concurrentCloseRaceDetector.analyze()
                .grades().stream().map(GradedFindings.Grade::evidence).toList());
    }

    @Test
    void aCloseTypedByTheInterfaceIsHeardThroughTheLockOwnerHook() throws Exception {
        try (RandomAccessFile file = file()) {
            inRun(() -> {
                AgentLockHooks.lockOwnerClosing(file);
                file.close();
            });
            inRun(() -> assertThrows(IOException.class, () -> AgentCloseHooks.rafWrite(file, 1)));
        }
        assertEquals(List.of("useAfterClose"), issues());
    }

    @Test
    void aNullReceiverIsLeftToTheCloseCallItself() throws Exception {
        inRun(() -> AgentLockHooks.lockOwnerClosing(null));
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues());
    }

    @Test
    void aFileFindingIsGradedObserved() throws Exception {
        try (RandomAccessFile file = file()) {
            inRun(() -> AgentCloseHooks.rafClose(file));
            inRun(() -> assertThrows(IOException.class, () -> AgentCloseHooks.rafSeek(file, 0)));
        }
        assertEquals(List.of(DetectorTrust.Evidence.OBSERVED), run.concurrentCloseRaceDetector.analyze()
                .grades().stream().map(GradedFindings.Grade::evidence).toList());
    }

    @Test
    void aZipClosedThroughTheInterfaceIsHeardToo() throws Exception {
        try (ZipFile zip = new ZipFile(zip().toFile())) {
            inRun(() -> {
                AgentLockHooks.lockOwnerClosing(zip);
                zip.close();
            });
            inRun(() -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.zipSize(zip)));
        }
        assertEquals(List.of("useAfterClose"), issues());
    }

    @Test
    void aDeflaterAndAnInflaterClosedThroughTheInterfaceAreHeardToo() throws Exception {
        // JDK 25 made both AutoCloseable; the hook takes the object, so this needs no such JDK.
        Deflater deflater = new Deflater();
        Inflater inflater = new Inflater();
        for (Object coder : List.of(deflater, inflater)) {
            AsyncTestContext own = new AsyncTestContext(AsyncTestConfig.builder()
                    .detectAll(false).detectConcurrentCloseRace(true).build());
            inRun(own, () -> AgentLockHooks.lockOwnerClosing(coder));
            inRun(own, () -> own.concurrentCloseRaceDetector.recordOperationStart(coder, "reset"));
            assertEquals(List.of("useAfterClose"), issues(own), coder.getClass().getSimpleName());
        }
        deflater.end();
        inflater.end();
    }

    @Test
    void aCloseTypedByTheInterfaceOverlapsAnOperationStillOpen() throws Exception {
        try (RandomAccessFile file = file()) {
            inRun(() -> run.concurrentCloseRaceDetector.recordOperationStart(file, "readFully"));
            inRun(() -> AgentLockHooks.lockOwnerClosing(file));
        }
        assertEquals(List.of("useDuringClose"), issues());
    }

    @Test
    void aZipSubclassThatInheritsCloseIsHeardBothWays() throws Exception {
        class PlainZip extends ZipFile {
            PlainZip() throws IOException {
                super(zip().toFile());
            }
        }
        for (FileClose close : List.<FileClose>of(AgentCloseHooks::zipClose, AgentLockHooks::lockOwnerClosing)) {
            AsyncTestContext own = new AsyncTestContext(AsyncTestConfig.builder()
                    .detectAll(false).detectConcurrentCloseRace(true).build());
            try (ZipFile zip = new PlainZip()) {
                inRun(own, () -> {
                    close.on(zip);
                    zip.close();
                });
                inRun(own, () -> assertThrows(IllegalStateException.class, () -> AgentCloseHooks.zipSize(zip)));
            }
            assertEquals(List.of("useAfterClose"), issues(own));
        }
    }

    @Test
    void aZipSubclassWithItsOwnCloseIsNotTakenAtTheJdksWord() throws Exception {
        class CountedZip extends JarFile {
            CountedZip() throws IOException {
                super(zip().toFile());
            }

            @Override
            public void close() {
                // counts down, still open
            }

            void reallyClose() throws IOException {
                super.close();
            }
        }
        CountedZip zip = new CountedZip();
        inRun(() -> AgentCloseHooks.zipClose(zip));
        inRun(() -> AgentLockHooks.lockOwnerClosing(zip));
        inRun(() -> assertEquals(1, AgentCloseHooks.zipSize(zip)));
        zip.reallyClose();
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(), "its close() closed nothing");
    }

    interface FileClose {
        void on(ZipFile zip) throws IOException;
    }

    @Test
    void aResourceOfTheUsersOwnIsNotRecordedFromItsCloseCall() throws Exception {
        Object own = new Object();
        inRun(() -> AgentLockHooks.lockOwnerClosing(own));
        inRun(() -> run.concurrentCloseRaceDetector.recordOperationStart(own, "read"));
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(),
                "a call site cannot tell a close that won its gate from one that returned at it");
    }

    @Test
    void aFileSubclassIsNotTakenAtTheJdksWord() throws Exception {
        Path path = Files.createTempFile(dir, "pooled", ".dat");
        class PooledFile extends RandomAccessFile {
            PooledFile() throws IOException {
                super(path.toFile(), "rw");
            }

            @Override
            public void close() {
                // handed back, still open
            }

            void reallyClose() throws IOException {
                super.close();
            }
        }
        PooledFile file = new PooledFile();
        inRun(() -> AgentCloseHooks.rafClose(file));
        inRun(() -> AgentCloseHooks.rafWrite(file, 1));
        // The same close typed as Closeable; the use is recorded by hand, as its own hooks skip it.
        inRun(() -> AgentLockHooks.lockOwnerClosing(file));
        inRun(() -> run.concurrentCloseRaceDetector.recordOperationStart(file, "write"));
        file.reallyClose();
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(), "its close() closed nothing");
    }

    @Test
    void outsideARunTheHooksOnlyMakeTheCall() throws Exception {
        try (ZipFile zip = new ZipFile(zip().toFile())) {
            assertEquals(1, AgentCloseHooks.zipSize(zip));
            AgentCloseHooks.zipClose(zip);
            assertThrows(IllegalStateException.class, () -> AgentCloseHooks.zipGetEntry(zip, "a.txt"));
        }
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues());
    }
}
