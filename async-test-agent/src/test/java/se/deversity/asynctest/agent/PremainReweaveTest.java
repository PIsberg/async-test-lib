package se.deversity.asynctest.agent;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The agent installed as {@code -javaagent:} does can weave a loaded class again.
 *
 * <p>{@link StaleCallerRetransformer} asks for that when a class turns out to hold a caller's wait helper (#715). The
 * transformer a startup attach installed was not one the JVM calls on a retransformation, so the request did nothing
 * there and only a runtime attach had the fix.
 *
 * <p>Weaving it again must load no class. One that loads on the weaving thread meanwhile is one the transformer is not
 * asked about, so it ran unwoven, with no word of it.
 *
 * <p>Its own class, since the agent installs at most once per JVM.
 */
@Tag("e2e")
class PremainReweaveTest {

    @Test
    @DisplayName("a caller is woven again once its wait helper loads (#715), and a class it names as that one loads")
    void aCallerIsWovenAgainForItsHelper() throws Exception {
        Instrumentation inst;
        try {
            inst = ByteBuddyAgent.install();
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            inst = null;
        }
        assumeTrue(inst != null, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        String caller = "com.example.agentfixture.StaleCallerSample";
        String named = "com.example.agentfixture.StaleNamedInASignature";
        PrintStream stderr = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            install("includes=com.example.agentfixture.Stale,collections=true,debug=true", inst);
            Class.forName(caller);
            Class.forName("com.example.agentfixture.StaleWaitHelper"); // it waits, which the caller's loop did not know
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (wovenTimes(said, caller) < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10); // a daemon thread weaves it again
            }
            Class.forName(named);
        } finally {
            System.setErr(stderr);
        }

        assertEquals(2, wovenTimes(said, caller), "once as it loaded and once when its wait helper turned up:\n"
                + said.toString(StandardCharsets.UTF_8));
        assertEquals(1, wovenTimes(said, named), "a class the caller names in a signature, loaded after that:\n"
                + said.toString(StandardCharsets.UTF_8));
    }

    void install(String options, Instrumentation inst) {
        AsyncTestAgent.premain(options, inst);
    }

    private static long wovenTimes(ByteArrayOutputStream said, String type) {
        return said.toString(StandardCharsets.UTF_8).lines()
                .filter(line -> line.equals("[ASYNC-TEST-AGENT] Instrumented " + type)).count();
    }
}
