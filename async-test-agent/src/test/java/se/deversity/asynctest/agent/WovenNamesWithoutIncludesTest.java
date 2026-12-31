package se.deversity.asynctest.agent;

import com.example.agentfixture.PooledAccessorBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.WovenCode;


import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that an agent told {@code fields=true} and no {@code includes=} tells the library which classes it wove, for a run to
 * say how many of them are not the test's own (#2352).
 *
 * <p>Separate class because {@code selfAttach} is at-most-once per JVM.
 */
@Tag("e2e")
class WovenNamesWithoutIncludesTest {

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

        AsyncTestAgent.selfAttach("fields=true");
    }

    @Test
    @DisplayName("the names of what was woven reach the library, those of what was left alone do not")
    void theLibraryLearnsTheNames() {
        PooledAccessorBean.use(new PooledAccessorBean.Conn());

        assertTrue(WovenCode.names().contains(PooledAccessorBean.class.getName()), "a woven class is named");
        assertTrue(WovenCode.names().stream().noneMatch(name -> name.startsWith("java.") || name.startsWith("se.deversity.asynctest.")),
                "the JDK's and the library's classes are never woven: " + WovenCode.names());
    }
}
