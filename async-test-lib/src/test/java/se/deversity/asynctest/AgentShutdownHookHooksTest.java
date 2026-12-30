package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.ShutdownHookMisuseDetector;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hooks that feed {@code SHUTDOWN_HOOK_MISUSE} (#2330) register and remove as the program asked. */
class AgentShutdownHookHooksTest {

    private static final Runtime JVM = Runtime.getRuntime();

    private final List<Thread> registered = new ArrayList<>();
    private ShutdownHookMisuseDetector detector;

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.SHUTDOWN_HOOK_MISUSE}).build()));
        detector = AsyncTestContext.shutdownHookMisuseDetector();
    }

    @AfterEach
    void leaveNoneBehind() {
        AsyncTestContext.uninstall();
        registered.forEach(JVM::removeShutdownHook);
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Thread openInANewRound() {
        detector.markInvocationStart();
        Thread hook = new Thread(() -> { });
        registered.add(hook);
        AgentThreadHooks.addShutdownHook(JVM, hook);
        return hook;
    }

    @Test
    void theJvmHasTheHookAndSoHasTheDetector() {
        Thread first = openInANewRound();
        openInANewRound();
        assertThrows(IllegalArgumentException.class, () -> JVM.addShutdownHook(first), "it is registered");
        assertEquals(2, findings().get(0).attributes().get("hooks"));

        assertTrue(AgentThreadHooks.removeShutdownHook(JVM, first));
        assertFalse(JVM.removeShutdownHook(first), "it is gone");
        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(AgentThreadHooks.removeShutdownHook(JVM, first), "the program learns that it was not there");
    }

    @Test
    void oneRegisteredTwiceIsRefusedAndStays() {
        Thread hook = openInANewRound();
        assertThrows(IllegalArgumentException.class, () -> AgentThreadHooks.addShutdownHook(JVM, hook));
        openInANewRound();

        assertEquals(2, findings().get(0).attributes().get("hooks"), "the refusal took nothing away");
    }

    @Test
    void oneThatRunsAlreadyIsRefusedAndNotCounted() {
        for (int i = 0; i < 2; i++) {
            detector.markInvocationStart();
            assertThrows(IllegalArgumentException.class, () -> AgentThreadHooks.addShutdownHook(JVM, Thread.currentThread()));
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void theCallsBehaveAsTheProgramsOwn() {
        assertThrows(NullPointerException.class, () -> AgentThreadHooks.addShutdownHook(JVM, null));
        assertThrows(NullPointerException.class, () -> AgentThreadHooks.removeShutdownHook(JVM, null));
        AsyncTestContext.uninstall();
        Thread hook = new Thread(() -> { });
        AgentThreadHooks.addShutdownHook(JVM, hook);
        assertTrue(AgentThreadHooks.removeShutdownHook(JVM, hook));
    }
}
