package se.deversity.asynctest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.io.PrintStream;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Event;
import org.slf4j.LoggerFactory;

import se.deversity.asynctest.diagnostics.HeldLocks;

/**
 * {@link SharedJvmGuard} is what makes one JVM for many test classes safe (#2336), and a guard that
 * is not registered, or compares nothing, looks exactly like a suite without leaks. So this runs a
 * class that leaves something behind, the way Surefire would, and requires it to fail.
 */
@E2E
class SharedJvmGuardTest {

    static final String LEFT = "asynctest.left-by-a-dummy";

    @Test
    @DisplayName("a class that leaves a system property behind fails, and the message names the property")
    void aLeftPropertyFailsTheClass() {
        try {
            List<String> failures = failuresOf(LeavesAPropertyDummy.class);
            assertEquals(1, failures.size(), "the class itself has to fail: " + failures);
            assertTrue(failures.get(0).contains("system property " + LEFT + " was null and is left"), failures.get(0));
            assertTrue(failures.get(0).contains("@IsolatedJvm"), "the message has to name the way out: " + failures.get(0));
        } finally {
            System.clearProperty(LEFT);
        }
    }

    @Test
    @DisplayName("a class that puts the property back passes, and so does one with a JVM of its own")
    void cleaningUpOrAnOwnJvmPasses() {
        try {
            assertEquals(List.of(), failuresOf(PutsThePropertyBackDummy.class));
            assertEquals(List.of(), failuresOf(HasItsOwnJvmDummy.class));
        } finally {
            System.clearProperty(LEFT);
        }
    }

    @Test
    @DisplayName("under pitest nothing is compared, where one failure costs the run its score")
    void aMutationRunIsNotCompared() {
        String before = System.setProperty(AllocationBudgets.MUTATION_RUN_PROPERTY, "true");
        try {
            assertEquals(List.of(), failuresOf(LeavesAPropertyDummy.class));
        } finally {
            System.clearProperty(LEFT);
            if (before == null) {
                System.clearProperty(AllocationBudgets.MUTATION_RUN_PROPERTY);
            } else {
                System.setProperty(AllocationBudgets.MUTATION_RUN_PROPERTY, before);
            }
        }
    }

    @Test
    @DisplayName("each piece of JVM-wide state it reads is compared")
    void everyPieceOfStateIsCompared() {
        assertChange("default uncaught exception handler", () -> {
            Thread.UncaughtExceptionHandler was = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> { });
            return () -> Thread.setDefaultUncaughtExceptionHandler(was);
        });
        assertChange("System.out", () -> {
            PrintStream was = System.out;
            System.setOut(new PrintStream(PrintStream.nullOutputStream()));
            return () -> System.setOut(was);
        });
        assertChange("System.err", () -> {
            PrintStream was = System.err;
            System.setErr(new PrintStream(PrintStream.nullOutputStream()));
            return () -> System.setErr(was);
        });
        assertChange("default locale", () -> {
            Locale was = Locale.getDefault();
            Locale.setDefault(Locale.of("sv", "SE", "asynctest"));
            return () -> Locale.setDefault(was);
        });
        assertChange("default time zone", () -> {
            TimeZone was = TimeZone.getDefault();
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Chatham"));
            return () -> TimeZone.setDefault(was);
        });
        assertChange("context class loader", () -> {
            ClassLoader was = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(null);
            return () -> Thread.currentThread().setContextClassLoader(was);
        });
        assertChange("interrupt flag", () -> {
            Thread.currentThread().interrupt();
            return Thread::interrupted;
        });
        assertChange("logger " + LEFT, () -> {
            Logger logger = (Logger) LoggerFactory.getLogger(LEFT);
            logger.setLevel(Level.TRACE);
            return () -> logger.setLevel(null);
        });
        assertChange("locks the test thread holds", () -> {
            Object lock = new Object();
            HeldLocks.acquired(lock);
            return () -> HeldLocks.released(lock);
        });
        assertChange("listeners in AsyncTestListenerRegistry", () -> {
            AsyncTestListener listener = new AsyncTestListener() { };
            AsyncTestListenerRegistry.register(listener);
            return () -> AsyncTestListenerRegistry.unregister(listener);
        });
    }

    @Test
    @DisplayName("the JVM looking up its time zone for the first time is no change")
    void theFirstTimeZoneLookupIsNoChange() {
        TimeZone was = TimeZone.getDefault();
        String property = System.getProperty("user.timezone");
        try {
            System.clearProperty("user.timezone");
            TimeZone.setDefault(null);
            SharedJvmGuard.State before = SharedJvmGuard.State.now();

            assertEquals(List.of(), before.changesTo(SharedJvmGuard.State.now()));
        } finally {
            TimeZone.setDefault(was);
            if (property != null) {
                System.setProperty("user.timezone", property);
            }
        }
    }

    private interface Change {
        Runnable makeAndReturnUndo();
    }

    private static void assertChange(String what, Change change) {
        SharedJvmGuard.State before = SharedJvmGuard.State.now();
        assertEquals(List.of(), before.changesTo(SharedJvmGuard.State.now()), "nothing changed yet");
        Runnable undo = change.makeAndReturnUndo();
        List<String> changes;
        try {
            changes = before.changesTo(SharedJvmGuard.State.now());
        } finally {
            undo.run();
        }
        assertEquals(1, changes.size(), what + ": " + changes);
        assertTrue(changes.get(0).startsWith(what), what + ": " + changes);
        assertEquals(List.of(), before.changesTo(SharedJvmGuard.State.now()), what + " was put back");
    }

    /** Through junit-platform.properties and the services file, as Surefire runs a class. */
    private static List<String> failuresOf(Class<?> dummy) {
        return EngineTestKit.engine("junit-jupiter")
                .enableImplicitConfigurationParameters(true)
                .selectors(selectClass(dummy))
                .execute()
                .allEvents()
                .failed()
                .stream()
                .map(SharedJvmGuardTest::messageOf)
                .toList();
    }

    private static String messageOf(Event event) {
        return event.getRequiredPayload(TestExecutionResult.class).getThrowable().map(Throwable::getMessage).orElse("");
    }
}

class LeavesAPropertyDummy {
    @Test
    void leavesIt() {
        System.setProperty(SharedJvmGuardTest.LEFT, "left");
    }
}

class PutsThePropertyBackDummy {
    @Test
    void putsItBack() {
        System.setProperty(SharedJvmGuardTest.LEFT, "left");
        System.clearProperty(SharedJvmGuardTest.LEFT);
    }
}

@IsolatedJvm("leaves a property behind to show that nobody compares it")
class HasItsOwnJvmDummy {
    @Test
    void leavesIt() {
        System.setProperty(SharedJvmGuardTest.LEFT, "left");
    }
}
