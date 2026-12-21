package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.report.Violation;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code FILE_CHECK_THEN_ACT} (#2034), each alone and on real files: a thread
 * finds something with one hook, another thread writes the file, and the first writes it with the
 * hook under test.
 */
class AgentFileCheckHooksTest {

    private static final StandardCopyOption REPLACE = StandardCopyOption.REPLACE_EXISTING;

    @TempDir
    private Path dir;

    private Path file;
    private Path source;
    private final ExecutorService first = Executors.newSingleThreadExecutor();
    private final ExecutorService second = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopThreads() {
        first.shutdownNow();
        second.shutdownNow();
    }

    /** Runs one step on {@code thread} and waits for it, so the steps happen in the order written. */
    private static void on(ExecutorService thread, Callable<?> step) throws Exception {
        thread.submit(step).get();
    }

    @BeforeEach
    void install() throws Exception {
        file = dir.resolve("model.bin");
        source = Files.writeString(dir.resolve("source.bin"), "mine");
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.FILE_CHECK_THEN_ACT}).build());
        AsyncTestContext.install(run);
        on(first, () -> AsyncTestContext.lend(run));
        on(second, () -> AsyncTestContext.lend(run));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private List<Violation> findingsAfter(Callable<?> check, Callable<?> act) throws Exception {
        on(first, check);
        on(second, () -> AgentIoHooks.filesWriteString(file, "theirs"));
        on(first, act);
        return AsyncTestContext.fileCheckThenActDetector().analyze().structuredViolations;
    }

    private void assertReported(String issue, Callable<?> check, Callable<?> act) throws Exception {
        List<Violation> found = findingsAfter(check, act);
        assertEquals(1, found.size(), found::toString);
        assertEquals(issue, found.get(0).attributes().get("issue"));
        assertTrue(String.valueOf(found.get(0).attributes().get("location")).contains("AgentFileCheckHooksTest"),
                "the place is the caller's, not the hook's: " + found);
        assertEquals("mine", Files.readString(file).strip(), "the hook made the write");
    }

    private boolean noFile() {
        boolean exists = AgentIoHooks.filesExists(file);
        assertFalse(exists);
        return exists;
    }

    private void assertReportedAfterAnAbsence(Callable<?> act) throws Exception {
        assertReported("staleAbsence", this::noFile, act);
    }

    private void assertReportedAfterARead(Callable<?> read) throws Exception {
        Files.writeString(file, "old");
        assertReported("lostUpdate", read, () -> AgentIoHooks.filesWriteString(file, "mine"));
    }

    @Test
    void notExists() throws Exception {
        assertReported("staleAbsence", () -> {
            assertTrue(AgentIoHooks.filesNotExists(file));
            return null;
        }, () -> AgentIoHooks.filesWriteString(file, "mine"));
    }

    @Test
    void fileExists() throws Exception {
        assertReported("staleAbsence", () -> {
            assertFalse(AgentIoHooks.fileExists(file.toFile()));
            return null;
        }, () -> AgentIoHooks.filesWriteString(file, "mine"));
    }

    @Test
    void aCheckThatFindsTheFileDecidesNothing() throws Exception {
        Files.writeString(file, "old");
        List<Violation> found = findingsAfter(() -> {
            assertTrue(AgentIoHooks.filesExists(file));
            assertFalse(AgentIoHooks.filesNotExists(file));
            assertTrue(AgentIoHooks.fileExists(file.toFile()));
            return null;
        }, () -> AgentIoHooks.filesWriteString(file, "mine"));
        assertTrue(found.isEmpty(), found::toString);
    }

    @Test
    void aFileNameNoPathCanHoldIsNotRecorded() {
        assertFalse(AgentIoHooks.fileExists(new File("a\0b")));
    }

    @Test
    void writeString() throws Exception {
        assertReportedAfterAnAbsence(() -> AgentIoHooks.filesWriteString(file, "mine", StandardCharsets.UTF_8));
    }

    @Test
    void writeBytes() throws Exception {
        assertReportedAfterAnAbsence(() -> AgentIoHooks.filesWrite(file, "mine".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void writeLines() throws Exception {
        assertReportedAfterAnAbsence(() -> AgentIoHooks.filesWrite(file, List.of("mine")));
    }

    @Test
    void writeLinesInACharset() throws Exception {
        assertReportedAfterAnAbsence(
                () -> AgentIoHooks.filesWrite(file, List.of("mine"), StandardCharsets.UTF_8));
    }

    @Test
    void copyFromAStream() throws Exception {
        assertReportedAfterAnAbsence(() -> AgentIoHooks.filesCopy(
                new ByteArrayInputStream("mine".getBytes(StandardCharsets.UTF_8)), file, REPLACE));
    }

    @Test
    void copyFromAFile() throws Exception {
        assertReportedAfterAnAbsence(() -> AgentIoHooks.filesCopy(source, file, REPLACE));
    }

    @Test
    void newOutputStream() throws Exception {
        assertReportedAfterAnAbsence(() -> {
            try (var out = AgentIoHooks.filesNewOutputStream(file)) {
                out.write("mine".getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
    }

    @Test
    void newBufferedWriter() throws Exception {
        assertReportedAfterAnAbsence(() -> {
            try (var out = AgentIoHooks.filesNewBufferedWriter(file)) {
                out.write("mine");
            }
            return null;
        });
    }

    @Test
    void newBufferedWriterInACharset() throws Exception {
        assertReportedAfterAnAbsence(() -> {
            try (var out = AgentIoHooks.filesNewBufferedWriter(file, StandardCharsets.UTF_8)) {
                out.write("mine");
            }
            return null;
        });
    }

    @Test
    void theReadsEachStartALostUpdate() throws Exception {
        assertReportedAfterARead(() -> AgentIoHooks.filesReadString(file));
    }

    @Test
    void readStringInACharset() throws Exception {
        assertReportedAfterARead(() -> AgentIoHooks.filesReadString(file, StandardCharsets.UTF_8));
    }

    @Test
    void readAllBytes() throws Exception {
        assertReportedAfterARead(() -> AgentIoHooks.filesReadAllBytes(file));
    }

    @Test
    void readAllLines() throws Exception {
        assertReportedAfterARead(() -> AgentIoHooks.filesReadAllLines(file));
    }

    @Test
    void readAllLinesInACharset() throws Exception {
        assertReportedAfterARead(() -> AgentIoHooks.filesReadAllLines(file, StandardCharsets.UTF_8));
    }

    @Test
    void copyToAStreamReadsTheFile() throws Exception {
        assertReportedAfterARead(() -> {
            var content = new ByteArrayOutputStream();
            assertEquals(3, AgentIoHooks.filesCopy(file, content));
            assertEquals("old", content.toString(StandardCharsets.UTF_8));
            return content;
        });
    }

    /** Opened before another thread's write and read after it: the read is what counts, not the open (#2247). */
    @Test
    void aStreamOpenedBeforeAWriteButReadAfterItIsSilent() throws Exception {
        assertSilentWhenReadAfterTheirWrite(() -> AgentIoHooks.filesNewInputStream(file), in -> {
            try (InputStream stream = (InputStream) in) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        });
    }

    @Test
    void aReaderOpenedBeforeAWriteButReadAfterItIsSilent() throws Exception {
        assertSilentWhenReadAfterTheirWrite(() -> AgentIoHooks.filesNewBufferedReader(file), in -> {
            try (BufferedReader reader = (BufferedReader) in) {
                return reader.readLine();
            }
        });
        assertSilentWhenReadAfterTheirWrite(() -> AgentIoHooks.filesNewBufferedReader(file, StandardCharsets.UTF_8), in -> {
            try (BufferedReader reader = (BufferedReader) in) {
                return reader.readLine();
            }
        });
    }

    /** The stream handed back is still a file's to the blocking-I/O-under-lock hooks. */
    @Test
    void theStreamHandedBackIsStillRealIo() throws Exception {
        Files.writeString(file, "old");
        try (InputStream in = AgentIoHooks.filesNewInputStream(file)) {
            assertTrue(AgentIoHooks.realIo(in), in.getClass().getName());
        }
    }

    /** Another file system's stream is handed back as it is, and stays out of the blocking-I/O hooks. */
    @Test
    void aZipFileSystemStreamIsNotWrapped() throws Exception {
        Path zip = file.resolveSibling("fs.zip");
        try (FileSystem fs = FileSystems.newFileSystem(zip, Map.of("create", "true"))) {
            Path inside = fs.getPath("/entry.txt");
            Files.writeString(inside, "zipped");
            try (InputStream in = AgentIoHooks.filesNewInputStream(inside)) {
                assertFalse(AgentIoHooks.realIo(in), in.getClass().getName());
                assertEquals("zipped", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    /** A read that threw read nothing: the read is recorded once it returned. */
    @Test
    void aReadThatThrowsReadsNothing() throws Exception {
        Files.writeString(file, "old");
        on(first, () -> {
            InputStream in = AgentIoHooks.filesNewInputStream(file);
            in.close();
            assertThrows(IOException.class, in::read, "premise: a read after close throws");
            return null;
        });
        on(second, () -> AgentIoHooks.filesWriteString(file, "theirs"));
        on(first, () -> AgentIoHooks.filesWriteString(file, "mine"));
        assertFalse(AsyncTestContext.fileCheckThenActDetector().analyze().hasIssues());
    }

    @Test
    void aStreamOpenedButNeverReadReadsNothing() throws Exception {
        Files.writeString(file, "old");
        on(first, () -> {
            AgentIoHooks.filesNewInputStream(file).close();
            return null;
        });
        on(second, () -> AgentIoHooks.filesWriteString(file, "theirs"));
        on(first, () -> AgentIoHooks.filesWriteString(file, "mine"));
        assertFalse(AsyncTestContext.fileCheckThenActDetector().analyze().hasIssues());
    }

    /** What a test hands the opened stream or reader to, to read it. */
    private interface ReadIt {
        String read(Object opened) throws IOException;
    }

    /** The first thread opens, the second writes, then the first reads what the second wrote and writes. */
    private void assertSilentWhenReadAfterTheirWrite(Callable<?> open, ReadIt read) throws Exception {
        Files.writeString(file, "old");
        Object[] opened = new Object[1];
        on(first, () -> opened[0] = open.call());
        on(second, () -> AgentIoHooks.filesWriteString(file, "theirs"));
        on(first, () -> {
            assertEquals("theirs", read.read(opened[0]), "premise: the read saw the other thread's write");
            return AgentIoHooks.filesWriteString(file, "mine");
        });
        List<Violation> found = AsyncTestContext.fileCheckThenActDetector().analyze().structuredViolations;
        assertTrue(found.isEmpty(), found::toString);
        AsyncTestContext.fileCheckThenActDetector().markInvocationStart(); // a fresh round for the next call
    }

    @Test
    void aStreamReadCountsWhereItIsRead() throws Exception {
        assertReportedAfterARead(() -> {
            try (var in = AgentIoHooks.filesNewInputStream(file)) {
                assertEquals("old", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            return null;
        });
    }

    // Every way of reading the wrapped stream records the read, and reads what the file holds (#2247).
    @Test
    void aStreamReadByReadCounts() throws Exception {
        everyReadOfTheStreamCounts("read");
    }

    @Test
    void aStreamReadByReadRangeCounts() throws Exception {
        everyReadOfTheStreamCounts("readRange");
    }

    @Test
    void aStreamReadByReadNBytesCounts() throws Exception {
        everyReadOfTheStreamCounts("readNBytes");
    }

    @Test
    void aStreamReadByReadNBytesIntoCounts() throws Exception {
        everyReadOfTheStreamCounts("readNBytesInto");
    }

    @Test
    void aStreamReadByTransferToCounts() throws Exception {
        everyReadOfTheStreamCounts("transferTo");
    }

    private void everyReadOfTheStreamCounts(String how) throws Exception {
        assertReportedAfterARead(() -> {
            try (InputStream in = AgentIoHooks.filesNewInputStream(file)) {
                String got = readBy(how, in);
                assertTrue(!got.isEmpty() && "old".startsWith(got), got);
            }
            return null;
        });
    }

    private static String readBy(String how, InputStream in) throws IOException {
        byte[] b = new byte[3];
        return switch (how) {
            case "read" -> String.valueOf((char) in.read());
            case "readRange" -> new String(b, 0, in.read(b, 0, 3), StandardCharsets.UTF_8);
            case "readNBytes" -> new String(in.readNBytes(3), StandardCharsets.UTF_8);
            case "readNBytesInto" -> new String(b, 0, in.readNBytes(b, 0, 3), StandardCharsets.UTF_8);
            case "transferTo" -> {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                in.transferTo(out);
                yield out.toString(StandardCharsets.UTF_8);
            }
            default -> throw new IllegalArgumentException(how);
        };
    }

    @Test
    void aReaderInACharset() throws Exception {
        assertReportedAfterARead(() -> {
            try (var in = AgentIoHooks.filesNewBufferedReader(file, StandardCharsets.UTF_8)) {
                assertEquals("old", in.readLine());
            }
            return null;
        });
    }

    @Test
    void aReader() throws Exception {
        assertReportedAfterARead(() -> {
            try (var in = AgentIoHooks.filesNewBufferedReader(file)) {
                assertEquals("old", in.readLine());
            }
            return null;
        });
    }

    @Test
    void lines() throws Exception {
        assertReportedAfterARead(() -> {
            try (var lines = AgentIoHooks.filesLines(file)) {
                assertEquals(List.of("old"), lines.toList());
            }
            return null;
        });
    }

    @Test
    void linesInACharset() throws Exception {
        assertReportedAfterARead(() -> {
            try (var lines = AgentIoHooks.filesLines(file, StandardCharsets.UTF_8)) {
                assertEquals(List.of("old"), lines.toList());
            }
            return null;
        });
    }

    /** What {@code FileOpenWeaver} makes of a {@code new FileWriter(target, append)} (#2238). */
    private static Object wovenWriter(Object target, boolean append, String text) throws IOException {
        AgentIoHooks.fileAppending(append);
        AgentIoHooks.fileOpeningToWrite(target);
        try (FileWriter out = new FileWriter(target.toString(), StandardCharsets.UTF_8, append)) {
            AgentIoHooks.fileOpened();
            out.write(text);
        }
        return target;
    }

    @Test
    void aConstructorThatEmptiesTheFileIsAWrite() throws Exception {
        assertReportedAfterAnAbsence(() -> wovenWriter(file.toFile(), false, "mine"));
    }

    @Test
    void aFileNamedByAStringIsTheSameFile() throws Exception {
        assertReportedAfterAnAbsence(() -> wovenWriter(file.toString(), false, "mine"));
    }

    @Test
    void aConstructorThatAppendsIsSilentAndForgetsThatItDid() throws Exception {
        List<Violation> found = findingsAfter(this::noFile, () -> wovenWriter(file.toFile(), true, "+"));
        assertTrue(found.isEmpty(), found::toString);
        assertEquals("theirs+", Files.readString(file));

        Files.delete(file);
        assertReportedAfterAnAbsence(() -> wovenWriter(file.toFile(), false, "mine"));
    }

    @Test
    void aConstructorThatReadsStartsALostUpdate() throws Exception {
        assertReportedAfterARead(() -> {
            AgentIoHooks.fileOpeningToRead(file.toFile());
            AgentIoHooks.fileOpened();
            return null;
        });
    }

    @Test
    void aConstructorThatThrewIsNotTakenForTheNextOne() throws Exception {
        Path other = dir.resolve("other.bin");
        List<Violation> found = findingsAfter(this::noFile, () -> {
            AgentIoHooks.fileOpeningToWrite(file.toFile()); // and the constructor throws
            AgentIoHooks.fileOpeningToRead(other.toFile());
            AgentIoHooks.fileOpened();
            return null;
        });
        assertTrue(found.isEmpty(), found::toString);
    }

    @Test
    void aNameNoPathCanHoldIsNotRecorded() throws Exception {
        on(first, () -> {
            AgentIoHooks.fileOpeningToWrite("a\0b");
            AgentIoHooks.fileOpened();
            AgentIoHooks.fileOpeningToWrite(null);
            AgentIoHooks.fileOpened();
            return null;
        });
        assertFalse(AsyncTestContext.fileCheckThenActDetector().analyze().hasIssues());
    }

    /** A {@code File} subclass may refuse {@code toPath()}; the hooks run inside user code and must not throw. */
    @Test
    void aFileWhosePathThrowsIsNotRecordedAndThrowsNothing() throws Exception {
        File refusing = new File(file.toString()) {
            private static final long serialVersionUID = 1L;

            @Override
            public Path toPath() {
                throw new IllegalStateException("no path for this file");
            }
        };
        on(first, () -> {
            assertFalse(AgentIoHooks.fileExists(refusing));
            AgentIoHooks.fileOpeningToWrite(refusing);
            AgentIoHooks.fileOpened();
            AgentIoHooks.fileOpeningToRead(refusing);
            AgentIoHooks.fileOpened();
            return null;
        });
        assertFalse(AsyncTestContext.fileCheckThenActDetector().analyze().hasIssues());
    }

    @Test
    void aChannelThatEmptiesTheFileIsAWrite() throws Exception {
        assertReportedAfterAnAbsence(() -> {
            try (FileChannel out = AgentIoHooks.fileChannelOpen(file, StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                return out.write(StandardCharsets.UTF_8.encode("mine"));
            }
        });
    }

    @Test
    void aChannelOpenedWithASetOfOptions() throws Exception {
        assertReportedAfterAnAbsence(() -> {
            try (FileChannel out = AgentIoHooks.fileChannelOpen(file,
                    Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
                return out.write(StandardCharsets.UTF_8.encode("mine"));
            }
        });
    }

    /** It has to open the file to lock it, and looks again once it holds the lock. */
    @Test
    void aChannelOpenedToTakeTheFileLockIsSilent() throws Exception {
        List<Violation> found = findingsAfter(this::noFile, () -> {
            try (FileChannel ch = AgentIoHooks.fileChannelOpen(file, StandardOpenOption.WRITE, StandardOpenOption.CREATE);
                 var lock = ch.lock()) {
                assertTrue(lock.isValid());
                return ch.size() > 0 ? 0 : ch.write(StandardCharsets.UTF_8.encode("mine"));
            }
        });
        assertTrue(found.isEmpty(), found::toString);
        assertEquals("theirs", Files.readString(file));
    }

    @Test
    void aChannelThatMayOnlyCreateClaimsTheFile() throws Exception {
        on(first, this::noFile);
        on(second, () -> {
            AgentIoHooks.fileChannelOpen(file, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW).close();
            return null;
        });
        on(first, () -> AgentIoHooks.filesWriteString(file, "mine"));
        assertEquals(1, AsyncTestContext.fileCheckThenActDetector().analyze().structuredViolations.size());
    }

    @Test
    void aMoveAfterAReadLosesTheUpdateToo() throws Exception {
        Files.writeString(file, "old");
        assertReported("lostUpdate", () -> AgentIoHooks.filesReadString(file),
                () -> AgentIoHooks.filesMove(source, file, REPLACE));
    }

    @Test
    void aMoveIntoPlaceAfterAnAbsenceIsSilent() throws Exception {
        List<Violation> found = findingsAfter(this::noFile, () -> AgentIoHooks.filesMove(source, file, REPLACE));
        assertTrue(found.isEmpty(), found::toString);
        assertEquals("mine", Files.readString(file));
    }

    @Test
    void anAppendIsSilent() throws Exception {
        List<Violation> found = findingsAfter(this::noFile,
                () -> AgentIoHooks.filesWriteString(file, "+", StandardOpenOption.APPEND));
        assertTrue(found.isEmpty(), found::toString);
        assertEquals("theirs+", Files.readString(file));
    }

    @Test
    void aClaimThatLosesThrowsAsTheJdkDoesAndIsSilent() {
        ExecutionException lost = assertThrows(ExecutionException.class, () -> findingsAfter(this::noFile,
                () -> AgentIoHooks.filesWriteString(file, "mine", StandardOpenOption.CREATE_NEW)));
        assertInstanceOf(FileAlreadyExistsException.class, lost.getCause());
        assertFalse(AsyncTestContext.fileCheckThenActDetector().analyze().hasIssues());
    }

    @Test
    void aWriteThatFailsOnTheOtherThreadsFileIsReported() throws Exception {
        assertThrows(ExecutionException.class, () -> findingsAfter(this::noFile, () -> {
            Files.delete(file);
            Files.createDirectories(file.resolve("in the way"));
            return AgentIoHooks.filesWriteString(file, "mine");
        }));
        assertEquals(1, AsyncTestContext.fileCheckThenActDetector().analyze().structuredViolations.size());
    }

    @Test
    void aCopyThatMayNotReplaceIsSilent() throws Exception {
        Path other = dir.resolve("other.bin");
        List<Violation> found = findingsAfter(this::noFile, () -> {
            AgentIoHooks.filesCopy(source, other);
            return AgentIoHooks.filesCopy(new ByteArrayInputStream(new byte[2]), dir.resolve("third.bin"));
        });
        assertTrue(found.isEmpty(), found::toString);
        assertEquals("mine", Files.readString(other));
    }

    @Test
    void withoutTheDetectorTheCallsAreTheJdks() throws Exception {
        AsyncTestContext.uninstall();

        assertFalse(AgentIoHooks.filesExists(file));
        assertFalse(AgentIoHooks.fileExists(file.toFile()));
        assertEquals(file, AgentIoHooks.filesWriteString(file, "mine"));
        assertEquals("mine", AgentIoHooks.filesReadString(file));
    }
}
