package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What a woven {@code ZipFile} call tells {@code CONCURRENT_CLOSE_RACE} (#2180). Each step runs on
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
