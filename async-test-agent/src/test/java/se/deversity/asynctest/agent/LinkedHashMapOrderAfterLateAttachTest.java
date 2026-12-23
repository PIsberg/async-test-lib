package se.deversity.asynctest.agent;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;

import java.util.Collections;
import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A {@code LinkedHashMap}'s order is read once the agent opened {@code java.util}, even when the
 * library first asked for it before the agent attached (#2103 review): in a reused fork an earlier
 * test class without the agent can be the first to ask. Its own class, so this JVM has neither
 * attached nor asked before the test starts.
 */
@Tag("e2e")
class LinkedHashMapOrderAfterLateAttachTest {

    @Test
    void anOrderFirstAskedBeforeTheAgentAttachedIsReadOnceItHas() throws ClassNotFoundException {
        Class.forName("se.deversity.asynctest.diagnostics.SelfGuard$LinkedHashMapOrder", true,
                getClass().getClassLoader());
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(
                Collections.synchronizedMap(new LinkedHashMap<>())), "not followed before the agent attached");

        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");

        assertTrue(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(
                Collections.synchronizedMap(new LinkedHashMap<>())),
                "an insertion-ordered map is followed once java.util is open");
    }
}
