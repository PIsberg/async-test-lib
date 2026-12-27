package se.deversity.asynctest.agent;

import com.example.agentfixture.OwnHashBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.Preset;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The hooks and the ordering model ask no object of the program for its {@code hashCode} or {@code equals} (#2295): the program's
 * code would run where the program did not call it, and two threads that equal each other would be taken for one.
 *
 * <p>With the one detector the ordering model feeds, since some others key what they record by the object itself.
 */
@Tag("e2e")
class OwnHashWeavingTest {

    private static AsyncFindings findings;
    private static final OwnHashBean CODE = new OwnHashBean();

    @BeforeAll
    static void attach() {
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

    @AsyncTest(threads = 2, invocations = 4, preset = Preset.NONE, includes = DetectorType.ATOMICITY_VIOLATIONS,
            useVirtualThreads = false, timeoutMs = 60_000)
    void threads() throws Exception {
        CODE.threads();
    }

    @AsyncTest(threads = 2, invocations = 4, preset = Preset.NONE, includes = DetectorType.ATOMICITY_VIOLATIONS,
            useVirtualThreads = false, timeoutMs = 60_000)
    void meetings() throws Exception {
        CODE.meetings();
    }

    @AsyncTest(threads = 2, invocations = 4, preset = Preset.NONE, includes = DetectorType.ATOMICITY_VIOLATIONS,
            useVirtualThreads = false, timeoutMs = 60_000)
    void locks() throws Exception {
        CODE.locks();
    }

    @AsyncTest(threads = 2, invocations = 4, preset = Preset.NONE, includes = {DetectorType.ATOMICITY_VIOLATIONS,
            DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS},
            useVirtualThreads = false, timeoutMs = 60_000)
    void pools() throws Exception {
        CODE.pools();
    }

    @AsyncTest(threads = 2, invocations = 4, preset = Preset.NONE, includes = DetectorType.ATOMICITY_VIOLATIONS,
            useVirtualThreads = false, timeoutMs = 60_000)
    void handOffs() throws Exception {
        CODE.handOffs();
    }

    @AsyncTest(threads = 1, invocations = 40, preset = Preset.NONE, includes = DetectorType.ATOMICITY_VIOLATIONS,
            useVirtualThreads = false, timeoutMs = 60_000)
    void alikeThreads() throws Exception {
        CODE.alikeThreadsRace();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            assertAll(
                    () -> assertEquals(List.of(), OwnHashBean.ASKED.stream()
                            // Byte Buddy notes the thread it transforms a class on by the thread's own hash.
                            .filter(caller -> !caller.contains("net.bytebuddy")).distinct().toList(), "who asked for a hash"),
                    () -> assertTrue(found.contains(".sharedByTwo"), "two threads that equal each other are two: " + found));
        } finally {
            findings.close();
        }
    }
}
