package se.deversity.asynctest.agent;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;

/** {@link UninstrumentedRoundsWeavingTest} with the agent attached to the running JVM; it installs once per JVM. */
@Tag("e2e")
class UninstrumentedRoundsAfterAttachTest extends UninstrumentedRoundsWeavingTest {

    @BeforeAll
    static void install() {
        UninstrumentedRoundsWeavingTest.instrumentation();
        AsyncTestAgent.selfAttach(UninstrumentedRoundsWeavingTest.OPTIONS);
    }
}
