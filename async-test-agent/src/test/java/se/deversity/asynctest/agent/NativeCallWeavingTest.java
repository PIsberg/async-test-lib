package se.deversity.asynctest.agent;

import com.example.agentfixture.UnlinkedNatives;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The attached agent turns a woven class's call to its own native method into an
 * {@code invokedynamic} (#2195), and the call still behaves as the native method does: here, one no
 * library provides, so it throws {@code UnsatisfiedLinkError}. A retransformation-capable
 * transformer added after the agent's sees the class as the agent left it.
 */
@Tag("e2e")
class NativeCallWeavingTest {

    private static final AtomicReference<byte[]> WOVEN = new AtomicReference<>();

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        Instrumentation instrumentation = ByteBuddyAgent.getInstrumentation();
        ClassFileTransformer capture = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                    ProtectionDomain domain, byte[] bytes) {
                if ("com/example/agentfixture/UnlinkedNatives".equals(className)) {
                    WOVEN.set(bytes.clone());
                }
                return null;
            }
        };
        // Retransformation-capable, like the agent's, so it runs after the agent's: the JVM calls
        // every incapable transformer first.
        instrumentation.addTransformer(capture, true);
        try {
            assertNotNull(UnlinkedNatives.lookup());   // loads the class, after both transformers
        } finally {
            instrumentation.removeTransformer(capture);
        }
    }

    @Test
    void theCallToTheNativeMethodIsAnInvokedynamicOfTheLibrarysBootstrap() {
        byte[] woven = WOVEN.get();
        assertNotNull(woven, "UnlinkedNatives was loaded before the capturing transformer was added");
        assertEquals(List.of("indy missing(I)I " + NativeCallWeaverTest.HOOKS + ".nativeCall 6:"
                        + "com/example/agentfixture/UnlinkedNatives.missing(I)I UnlinkedNatives.missing"),
                NativeCallWeaverTest.calls(woven, "call"));
    }

    @Test
    void theWovenCallStillThrowsWhatTheNativeMethodThrows() {
        assertThrows(UnsatisfiedLinkError.class, () -> UnlinkedNatives.call(1));
    }

    /**
     * A native a subclass inherits without redeclaring it is woven through the subclass the call
     * names, and the woven call links to the inherited method (#2198 review): a bootstrap that could
     * not resolve it would throw a BootstrapMethodError, not what the native method throws.
     */
    @Test
    void aNativeInheritedThroughASubclassIsWovenAndStillLinks() {
        byte[] woven = WOVEN.get();
        assertNotNull(woven, "UnlinkedNatives was loaded before the capturing transformer was added");
        List<String> calls = NativeCallWeaverTest.calls(woven, "callInherited");
        assertEquals(1, calls.size(), calls.toString());
        assertTrue(calls.get(0).startsWith("indy inherited(I)I " + NativeCallWeaverTest.HOOKS + ".nativeCall 6:"
                + "com/example/agentfixture/UnlinkedNatives$Sub.inherited(I)I"), calls.get(0));
        assertThrows(UnsatisfiedLinkError.class, () -> UnlinkedNatives.callInherited(1));
    }
}
