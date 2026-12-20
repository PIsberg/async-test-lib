package se.deversity.asynctest.agent;

import com.example.agentfixture.LockFileBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.report.Violation;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A {@code java.io} constructor that empties a file which is already empty, and is followed by a lock
 * on that file, is the lock-file idiom and writes nothing; followed by anything else it is still a
 * write (#2242 review). Through the real weaver, since the file behind a channel is only readable
 * once the agent opened {@code sun.nio.ch}.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it its
 * own JVM.
 */
@Tag("e2e")
class LockFileOpenWeavingTest {

    @TempDir
    private Path dir;

    private File file;
    private final ExecutorService first = Executors.newSingleThreadExecutor();
    private final ExecutorService second = Executors.newSingleThreadExecutor();

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    @BeforeEach
    void install() throws Exception {
        file = dir.resolve("app.lock").toFile();
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.FILE_CHECK_THEN_ACT}).build());
        AsyncTestContext.install(run);
        for (ExecutorService thread : List.of(first, second)) {
            on(thread, () -> {
                AsyncTestContext.install(run);
                return null;
            });
        }
    }

    @AfterEach
    void uninstall() throws Exception {
        for (ExecutorService thread : List.of(first, second)) {
            on(thread, () -> {
                AsyncTestContext.uninstall();
                return null;
            });
        }
        AsyncTestContext.uninstall();
        first.shutdownNow();
        second.shutdownNow();
    }

    /** Runs one step on {@code thread} and waits for it, so the steps happen in the order written. */
    private static void on(ExecutorService thread, Callable<?> step) throws Exception {
        thread.submit(step).get();
    }

    /** The first thread finds no file, the second creates it empty, then the first does {@code act}. */
    private List<Violation> afterAStaleAbsence(Callable<?> act) throws Exception {
        on(first, () -> {
            assertFalse(LockFileBean.exists(file));
            return null;
        });
        on(second, () -> {
            LockFileBean.create(file);
            return null;
        });
        on(first, act);
        return AsyncTestContext.fileCheckThenActDetector().analyze().structuredViolations;
    }

    @Test
    void aFileOpenedOnlyToLockItIsNoWrite() throws Exception {
        List<Violation> found = afterAStaleAbsence(() -> LockFileBean.openAndLock(file));
        assertTrue(found.isEmpty(), found::toString);
    }

    /** Both threads open before either created the file, the order the barrier makes likely. */
    @Test
    void twoThreadsThatOpenTheLockFileBeforeItExistsWriteNothing() throws Exception {
        on(first, () -> {
            assertFalse(LockFileBean.exists(file));
            return null;
        });
        on(second, () -> {
            assertFalse(LockFileBean.exists(file));
            return null;
        });
        on(first, () -> LockFileBean.openAndLock(file));
        on(second, () -> LockFileBean.openAndLock(file));
        List<Violation> found = AsyncTestContext.fileCheckThenActDetector().analyze().structuredViolations;
        assertTrue(found.isEmpty(), found::toString);
    }

    @Test
    void anEmptyFileOpenedAndWrittenIsStillAWrite() throws Exception {
        List<Violation> found = afterAStaleAbsence(() -> {
            LockFileBean.openAndWrite(file);
            return null;
        });
        assertEquals(1, found.size(), found::toString);
        assertEquals("staleAbsence", found.get(0).attributes().get("issue"));
    }
}
