package se.deversity.asynctest.agent;

import com.example.agentfixture.UnlinkedNatives;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An FFM downcall that blocks in the kernel, on the virtual threads of a run, is a long native hold
 * with nothing recorded (#2195): the agent wraps the handle a woven {@code Linker.downcallHandle}
 * returns. The test sources compile for Java 21, where {@code java.lang.foreign} is a preview API,
 * so the woven call is in a class generated here and the linker is reached by reflection. The
 * native function is {@code Sleep} from kernel32 on Windows and {@code usleep} from the C library
 * elsewhere. Runs on JDK 22 and later.
 */
@Tag("e2e")
class NativeDowncallWeavingTest {

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static final String NAME = "com/example/agentfixture/GeneratedDowncalls";

    private static AsyncFindings findings;
    private static MethodHandle sleep;

    @BeforeAll
    static void attachAndLink() throws Throwable {
        assumeTrue(Runtime.version().feature() >= 22,
                "java.lang.foreign is final API from JDK 22; this JDK is " + Runtime.version());
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        byte[] bytes = NativeCallWeaverTest.bindings(Opcodes.V21, NAME);
        Class<?> generated = UnlinkedNatives.lookup().defineClass(bytes);
        MethodHandle link = UnlinkedNatives.lookup().findStatic(generated, "link",
                MethodType.methodType(Object.class, Object.class, Object.class, Object.class));
        sleep = (MethodHandle) link.invoke(linker(), symbol(), descriptor());
        findings = AsyncFindings.collect();
    }

    private static Object linker() throws ReflectiveOperationException {
        return Class.forName("java.lang.foreign.Linker").getMethod("nativeLinker").invoke(null);
    }

    private static Object symbol() throws ReflectiveOperationException {
        Class<?> linker = Class.forName("java.lang.foreign.Linker");
        Class<?> symbols = Class.forName("java.lang.foreign.SymbolLookup");
        Object lookup;
        if (WINDOWS) {
            Class<?> arena = Class.forName("java.lang.foreign.Arena");
            lookup = symbols.getMethod("libraryLookup", String.class, arena)
                    .invoke(null, "kernel32", arena.getMethod("global").invoke(null));
        } else {
            lookup = linker.getMethod("defaultLookup").invoke(linker());
        }
        Optional<?> found = (Optional<?>) symbols.getMethod("find", String.class)
                .invoke(lookup, WINDOWS ? "Sleep" : "usleep");
        return found.orElseThrow();
    }

    private static Object descriptor() throws ReflectiveOperationException {
        Class<?> layout = Class.forName("java.lang.foreign.MemoryLayout");
        Class<?> descriptors = Class.forName("java.lang.foreign.FunctionDescriptor");
        Object javaInt = Class.forName("java.lang.foreign.ValueLayout").getField("JAVA_INT").get(null);
        Object arguments = Array.newInstance(layout, 1);
        Array.set(arguments, 0, javaInt);
        return WINDOWS
                ? descriptors.getMethod("ofVoid", arguments.getClass()).invoke(null, arguments)
                : descriptors.getMethod("of", layout, arguments.getClass()).invoke(null, javaInt, arguments);
    }

    @AsyncTest(threads = 2, invocations = 3, useVirtualThreads = true,
            includes = DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD)
    void sleepInNativeCode() throws Throwable {
        sleep.invokeWithArguments(WINDOWS ? 20 : 20_000);
    }

    @AfterAll
    static void verdict() {
        if (findings == null) {
            return; // skipped below JDK 22
        }
        try {
            assertTrue(findings.violations().stream().anyMatch(v -> v.toString().contains(
                            "Long native hold in downcall made at com.example.agentfixture.GeneratedDowncalls.link")),
                    "every round's two virtual threads slept 20 ms in a native function through a handle the "
                            + "woven downcallHandle made, and no long native hold named it, so the handle was "
                            + "not wrapped or the wrapper did not reach the detector. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
