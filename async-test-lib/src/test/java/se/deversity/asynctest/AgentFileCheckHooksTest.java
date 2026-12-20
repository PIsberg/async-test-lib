package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.report.Violation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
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
