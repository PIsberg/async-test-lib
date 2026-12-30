package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Tag;

import java.lang.instrument.Instrumentation;

/** {@link PremainReweaveTest} with the agent attached to the running JVM; it installs once per JVM. */
@Tag("e2e")
class ReweaveAfterAttachTest extends PremainReweaveTest {

    @Override
    void install(String options, Instrumentation inst) {
        AsyncTestAgent.agentmain(options, inst);
    }
}
