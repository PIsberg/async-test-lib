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
 * Pins that an agent with an {@code includes=} hands over no names: the classes were chosen (#2352).
 *
 * <p>Separate class because {@code selfAttach} is at-most-once per JVM.
 */
@Tag("e2e")
class WovenNamesWithIncludesTest {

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

        AsyncTestAgent.selfAttach("fields=true,includes=com.example.agentfixture");
    }

    @Test
    @DisplayName("includes= chose the classes, so there is nothing to say about them")
    void nothingIsHandedOver() {
        PooledAccessorBean.use(new PooledAccessorBean.Conn());

        assertTrue(WovenCode.names().isEmpty(), "named: " + WovenCode.names());
    }
}
