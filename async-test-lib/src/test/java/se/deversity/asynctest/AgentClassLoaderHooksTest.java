package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hooks that feed {@code NON_PARALLEL_CAPABLE_CLASSLOADER} (#2329) load as the program asked, and are heard. */
class AgentClassLoaderHooksTest {

    private AsyncTestContext context;

    /** Finds what this test's loader finds. */
    private static final class Plugin extends ClassLoader {
        Plugin() {
            super(AgentClassLoaderHooksTest.class.getClassLoader());
        }
    }

    @BeforeEach
    void install() {
        context = new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER}).build());
        AsyncTestContext.install(context);
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static List<Violation> findings() {
        return AsyncTestContext.nonParallelCapableClassLoaderDetector().analyze().structuredViolations;
    }

    /** A load that may fail, on a thread of its own. */
    private interface Load {
        Class<?> run() throws ClassNotFoundException;
    }

    private void onAnotherThread(Load load) throws InterruptedException {
        Thread thread = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                assertEquals(String.class, load.run());
            } catch (ClassNotFoundException e) {
                throw new AssertionError(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        thread.start();
        thread.join();
    }

    @Test
    void loadClassAndForNameAreOneLoadEach() throws Exception {
        Plugin plugin = new Plugin();
        assertSame(String.class, AgentThreadHooks.loadClass(plugin, "java.lang.String"));
        assertTrue(findings().isEmpty(), "one thread: " + findings());

        onAnotherThread(() -> AgentThreadHooks.classForName("java.lang.String", true, plugin));
        assertEquals("Plugin", findings().get(0).attributes().get("loader"));
    }

    @Test
    void aLoadThatFailsEndsToo() throws Exception {
        Plugin plugin = new Plugin();
        assertThrows(ClassNotFoundException.class, () -> AgentThreadHooks.loadClass(plugin, "com.example.Missing"));
        assertThrows(ClassNotFoundException.class, () -> AgentThreadHooks.classForName("com.example.Missing", false, plugin));

        // Had one not ended, holding its lock would look like that loader calling into the other.
        Plugin other = new Plugin();
        synchronized (plugin) {
            AgentThreadHooks.loadClass(other, "java.lang.String");
            AgentThreadHooks.classForName("java.lang.String", false, other);
        }
        synchronized (other) {
            AgentThreadHooks.loadClass(plugin, "java.lang.String");
        }
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void theCallsBehaveAsTheProgramsOwn() throws Exception {
        assertSame(String.class, AgentThreadHooks.classForName("java.lang.String", true, null));
        assertThrows(NullPointerException.class, () -> AgentThreadHooks.loadClass(null, "java.lang.String"));
        AsyncTestContext.uninstall();
        assertSame(String.class, AgentThreadHooks.loadClass(new Plugin(), "java.lang.String"));
        assertSame(String.class, AgentThreadHooks.classForName("java.lang.String", true, new Plugin()));
    }
}
