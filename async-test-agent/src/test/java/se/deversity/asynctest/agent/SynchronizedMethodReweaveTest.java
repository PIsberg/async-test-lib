package se.deversity.asynctest.agent;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The JVM weaves a loaded class again from its class file and refuses one whose modifiers differ from what it loaded
 * (#2113). So a class that came in as blocks has to become blocks every time, and one that was there before the agent
 * never.
 *
 * <p>Its own class, since the agent installs at most once per JVM.
 */
@Tag("e2e")
class SynchronizedMethodReweaveTest {

    @Test
    @DisplayName("a loaded class is woven again with the modifiers it has, whichever it came in with")
    void wovenAgain() throws Exception {
        Instrumentation inst;
        try {
            inst = ByteBuddyAgent.install();
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            inst = null;
        }
        assumeTrue(inst != null, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        Class<?> before = Class.forName("com.example.agentfixture.LockGuardedCounters");
        AsyncTestAgent.premain("includes=com.example.agentfixture,fields=true,synchronizedMethods=true", inst);
        Class<?> after = Class.forName("com.example.agentfixture.SynchronizedMethodLedger");

        assertTrue(Modifier.isSynchronized(before.getMethod("incrementInSynchronizedMethod").getModifiers()));
        assertFalse(Modifier.isSynchronized(after.getMethod("entries").getModifiers()));

        Instrumentation instrumentation = inst;
        assertDoesNotThrow(() -> instrumentation.retransformClasses(after), "came in as blocks");
        assertDoesNotThrow(() -> instrumentation.retransformClasses(before), "came in with its flags");

        Object ledger = after.getConstructor().newInstance();
        Method enter = after.getMethod("enter", int.class);
        enter.invoke(ledger, 1);
        assertEquals(1, after.getMethod("entries").invoke(ledger));
        assertFalse(Thread.holdsLock(ledger));
    }
}
