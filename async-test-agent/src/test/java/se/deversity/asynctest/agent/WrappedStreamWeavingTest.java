package se.deversity.asynctest.agent;

import com.example.agentfixture.CapturingStreams;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A stream of the user's own is reported when threads write it directly, and not when each write comes
 * through a JDK wrapper that holds its lock around the call (#1982).
 */
@Tag("e2e")
class WrappedStreamWeavingTest {

    private static AsyncFindings findings;
    private static final CapturingStreams STREAMS = new CapturingStreams();
    private static final AtomicInteger CALLS = new AtomicInteger();

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void everyThreadWritesTheStream() {
        STREAMS.writeDirectly();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void everyThreadPrints() {
        STREAMS.printLines();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void everyThreadWritesThroughAWriter() throws IOException {
        STREAMS.writeBuffered();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void everyThreadPrintsToACapture() {
        STREAMS.printCaptured();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void everyThreadPrintsToAHalfSynchronizedStream() {
        STREAMS.printHalfSynchronized();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void everyThreadPrintsThroughAWrapperOfItsOwn() {
        STREAMS.printThroughOwnWrapper();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void someThreadsGoAroundTheWrapper() {
        STREAMS.writeBothWays(CALLS.getAndIncrement() % 2 == 0);
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void theWritersOwnLockCovers() throws IOException {
        STREAMS.writeText();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void theWritersCharArrayWriteTakesNoLock() throws IOException {
        STREAMS.writeChars();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            assertAll(
                    () -> assertTrue(found.contains("racedCount"), "written directly by four threads: " + found),
                    () -> assertTrue(found.contains("bothWaysCount"), "half the threads took no lock: " + found),
                    () -> assertTrue(found.contains("unlockedLines"), "Writer.write(char[]) takes no lock: " + found),
                    () -> assertTrue(found.contains("perThreadCount"), "a wrapper per thread shares no lock: " + found),
                    () -> assertTrue(findings.violationsFrom("StringBuilderDetector").isEmpty(),
                            "PrintStream locks each println: " + findings.violationsFrom("StringBuilderDetector")),
                    () -> assertTrue(findings.violationsFrom("SharedCollectionDetector").isEmpty(),
                            "PrintStream locks each println: " + findings.violationsFrom("SharedCollectionDetector")),
                    () -> assertFalse(found.contains("printedCount"), "PrintStream locks each println: " + found),
                    () -> assertFalse(found.contains("halfSynchronizedCount"),
                            "PrintStream locks around write and flush alike: " + found),
                    () -> assertFalse(found.contains("bufferedCount"), "BufferedWriter locks each write: " + found),
                    () -> assertFalse(found.contains(".lockedLines"), "Writer.write(String) takes the lock: " + found));
        } finally {
            findings.close();
        }
    }
}
