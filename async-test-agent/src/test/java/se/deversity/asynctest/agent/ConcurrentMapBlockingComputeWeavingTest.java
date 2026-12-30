package se.deversity.asynctest.agent;

import com.example.agentfixture.RateCaches;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Functions of a {@code ConcurrentHashMap} that wait with a bin locked, found through the real weaver
 * with nothing recorded (#2325). {@link ConcurrentMapBlockingComputeSparesCachesThatLoadOutsideTest}
 * runs the correct twins in a class of its own.
 */
@Tag("e2e")
class ConcurrentMapBlockingComputeWeavingTest {

    @TempDir
    private static Path dir;

    private static Path template;

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithCollectionWeaving() throws IOException {
        template = Files.writeString(dir.resolve("mail.txt"), "hello");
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
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFetchRunsInTheMap() {
        RateCaches.fetchedInComputeIfAbsent();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionWaitsForATask() {
        RateCaches.awaitedInMerge();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionReadsAFile() {
        RateCaches.readInCompute(template);
    }

    /** On platform threads: the JVM keeps no count of the times a virtual thread waited for a monitor. */
    @AsyncTest(threads = 4, invocations = 5, useVirtualThreads = false,
            includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionWaitsToEnterABlock() {
        RateCaches.auditedInCompute(4);
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("ConcurrentMapBlockingCompute");
            assertEquals(4, found.size(), found::toString);
            String text = found.toString();
            assertTrue(text.contains("Thread.sleep at RateCaches") && text.contains("ConcurrentHashMap.computeIfAbsent"),
                    text);
            assertTrue(text.contains("Future.get at RateCaches") && text.contains("ConcurrentHashMap.merge"), text);
            assertTrue(text.contains("Files.readString at RateCaches") && text.contains("ConcurrentHashMap.compute "),
                    text);
            assertTrue(text.contains("synchronized (held by another thread) at RateCaches"), text);
        } finally {
            findings.close();
        }
    }
}
