package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which class loaders the agent weaves: only one that finds the library classes woven code
 * calls (#1833). {@code AgentJarPremainIT} runs a class from a loader that sees none of them
 * under the packaged agent; this pins the partial case, a loader that hides one package.
 */
class LibraryVisibilityTest {

    @Test
    void theApplicationLoaderSeesTheLibrary() {
        ClassLoader app = LibraryVisibilityTest.class.getClassLoader();

        assertTrue(AsyncTestAgent.libraryVisibleFrom(app, true, false));
    }

    @Test
    void aLoaderBesideThePlatformLoaderDoesNot() throws Exception {
        try (URLClassLoader isolated = new URLClassLoader(new URL[0], ClassLoader.getPlatformClassLoader())) {
            assertFalse(AsyncTestAgent.libraryVisibleFrom(isolated, false, false),
                    "woven, its classes would fail with NoClassDefFoundError: TelemetryRegistry");
        }
    }

    @Test
    void aLoaderHidingTheHookPackageIsWovenOnlyWithoutCollections() throws Exception {
        ClassLoader telemetryOnly = new ClassLoader(LibraryVisibilityTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("se.deversity.asynctest.")
                        && !name.startsWith(TelemetryRegistry.class.getPackageName() + ".")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        assertTrue(AsyncTestAgent.libraryVisibleFrom(telemetryOnly, false, false),
                "without collection weaving the woven code calls TelemetryRegistry alone");
        ClassLoader again = new ClassLoader(telemetryOnly) { };
        assertFalse(AsyncTestAgent.libraryVisibleFrom(again, true, false),
                "collection weaving calls AgentConstructionHooks, which this loader cannot find");
    }
}
