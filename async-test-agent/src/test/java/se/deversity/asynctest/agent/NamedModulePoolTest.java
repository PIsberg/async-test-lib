package se.deversity.asynctest.agent;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentPoolHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.report.Violation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.instrument.Instrumentation;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A pool in a named module can be asked where an object is (#2211).
 *
 * <p>commons-pool2 is the explicit module {@code org.apache.commons.pool2} since 2.12.0: it exports
 * {@code impl} and opens nothing, so on a module path the library could not read the pool's table and
 * no use after a return was reported. The fixture pool is put in such a module here, a new layer per
 * test, since what was read of a class is kept for the class.
 */
@Tag("e2e")
class NamedModulePoolTest {

    private static final String API = "com.example.unwoven.commons.pool2";
    private static final String IMPL = API + ".impl";

    private static Instrumentation inst;

    /** The pool the last run could not ask, or {@code null}. */
    private static volatile String unreadable;

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            inst = ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
    }

    @Test
    @DisplayName("a use after the return to a pool in a named module is reported once the agent opened it")
    void aPoolInANamedModuleIsAsked() throws Throwable {
        Class<?> pool = namedPool();
        UpdaterAccess.openTo(inst, pool.getClassLoader(), pool.getModule(), false, false);

        assertEquals(1, useAfterReturn(pool).size(), "the pool says the connection is idle, so the use is stale");
        assertNull(unreadable, "a pool that answered is not named as one that could not");
    }

    @Test
    @DisplayName("a pool in a layer whose loader was handled before is opened too (#2211 review)")
    void aLayerOfAHandledLoaderIsOpened() throws Exception {
        Class<?> pool = namedPool();
        Module library = TelemetryRegistry.class.getModule();
        UpdaterAccess.openTo(inst, pool.getClassLoader(), null, false, false); // a class of its unnamed module
        assertFalse(pool.getModule().isOpen(IMPL, library), "no class of the layer was woven yet");

        UpdaterAccess.openTo(inst, pool.getClassLoader(), pool.getModule(), false, false);

        assertTrue(pool.getModule().isOpen(IMPL, library), "the layer is the module's, not the loader's");
    }

    @Test
    @DisplayName("without the opening nothing is reported: the twin that shows the opening is what does it")
    void aPoolInAClosedModuleConfirmsNothing() throws Throwable {
        assertTrue(useAfterReturn(namedPool()).isEmpty(), "the read of the pool's table is refused");
        assertEquals(IMPL + ".GenericObjectPool", unreadable, "and the run says which pool it could not ask");
    }

    @Test
    @DisplayName("the pool's implementation package is opened to the library alone")
    void onlyTheImplementationPackageIsOpenedToTheLibraryOnly() throws Exception {
        Class<?> pool = namedPool();
        Module module = pool.getModule();
        Module library = TelemetryRegistry.class.getModule();
        assertFalse(module.isOpen(IMPL, library), "closed to begin with, or this proves nothing");

        UpdaterAccess.openTo(inst, pool.getClassLoader(), module, false, false);

        assertTrue(module.isOpen(IMPL, library), "the library reads the pool's table there");
        assertFalse(module.isOpen(IMPL), "the package must not be opened to every module");
        assertFalse(module.isOpen(API, library), "only the package holding the tables");
    }

    /** Returns a connection to a pool of class {@code pool}, then uses it, and {@return what was reported}. */
    private static List<Violation> useAfterReturn(Class<?> type) throws Throwable {
        Object pool = type.getConstructor().newInstance();
        Object conn = new Object();
        type.getMethod("addObject", Object.class).invoke(pool, conn);
        AsyncTestConfig config = AsyncTestConfig.builder().threads(1).invocations(1)
                .includes(new DetectorType[] {DetectorType.POOLED_OBJECT_USE_AFTER_RETURN})
                .timeoutMs(60_000).licenseMockMode(true).build();
        return AsyncTestRunner.run(config, () -> {
            AgentPoolHooks.taken(type.getMethod("borrowObject").invoke(pool), pool);
            AgentPoolHooks.offered(conn, pool);
            type.getMethod("returnObject", Object.class).invoke(pool, conn);
            AgentPoolHooks.accessed(conn, false, "Conn.rows");
            unreadable = AsyncTestContext.get().unreadablePool();
        }).violationsFrom("PooledObjectUseAfterReturn");
    }

    private static Class<?> namedPool() throws Exception {
        ModuleDescriptor descriptor = ModuleDescriptor.newModule("asynctest.namedpool").exports(API).exports(IMPL).build();
        Path classes = Path.of(NamedModulePoolTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ModuleLayer layer = NamedFixtureLayer.module(descriptor, classes);
        Class<?> pool = Class.forName(IMPL + ".GenericObjectPool", true, layer.findLoader("asynctest.namedpool"));
        assertTrue(pool.getModule().isNamed(), "the pool must be in a named module, or this proves nothing");
        return pool;
    }
}
