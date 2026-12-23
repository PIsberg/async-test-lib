package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.VirtualThreadNativeCarrierHoldDetector;
import se.deversity.asynctest.report.Violation;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a native call the agent wrapped tells {@code VIRTUAL_THREAD_NATIVE_CARRIER_HOLD} (#2195). A
 * Java method that sleeps stands in for the native function: the wrapper cannot tell the two apart,
 * which is the point, since it brackets whatever handle the linker or the bootstrap gave it.
 */
class AgentNativeHooksTest {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    static int blockingNative(int millis) throws InterruptedException {
        Thread.sleep(millis);
        return millis;
    }

    static void blockingVoid(int millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    static int failingNative(int millis) throws InterruptedException {
        Thread.sleep(millis);
        throw new IllegalStateException("native call failed");
    }

    private static MethodHandle handle(String name, Class<?> returned) throws ReflectiveOperationException {
        return LOOKUP.findStatic(AgentNativeHooksTest.class, name, MethodType.methodType(returned, int.class));
    }

    /** Runs {@code body} on a virtual thread working for a run with only this detector on, and returns its report. */
    private static VirtualThreadNativeCarrierHoldDetector.Report onVirtualThreadInARun(ThrowingBody body)
            throws InterruptedException {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectVirtualThreadNativeCarrierHold(true).build());
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread.ofVirtual().start(() -> {
            AsyncTestContext.install(run);
            try {
                body.run();
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - handed back to the test thread
                failed.set(t);
            } finally {
                AsyncTestContext.uninstall();
            }
        }).join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
        return run.virtualThreadNativeCarrierHoldDetector.analyze();
    }

    interface ThrowingBody {
        void run() throws Throwable;
    }

    @Test
    void aWrappedCallThatBlocksOnAVirtualThreadIsALongHold() throws Exception {
        MethodHandle wrapped = AgentNativeHooks.wrap(handle("blockingNative", int.class), "rocksdb_get");
        assertEquals(MethodType.methodType(int.class, int.class), wrapped.type());

        var report = onVirtualThreadInARun(() -> assertEquals(15, (int) wrapped.invokeExact(15)));

        List<Violation> found = report.structuredViolations;
        assertEquals(1, found.size(), report::toString);
        assertEquals("longNativeHold", found.get(0).attributes().get("issue"));
        assertEquals("rocksdb_get", found.get(0).attributes().get("call"));
    }

    @Test
    void aWrappedCallThatThrowsStillEndsItsHold() throws Exception {
        MethodHandle wrapped = AgentNativeHooks.wrap(handle("failingNative", int.class), "sqlite3_step");

        var report = onVirtualThreadInARun(() -> {
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> {
                        int ignored = (int) wrapped.invokeExact(15);
                    });
            assertEquals("native call failed", thrown.getMessage());
        });

        // A hold is judged when it ends, so a finding means the wrapper's finally ran.
        assertEquals(1, report.structuredViolations.size(), report::toString);
        assertEquals("sqlite3_step", report.structuredViolations.get(0).attributes().get("call"));
    }

    @Test
    void aVoidCallIsWrappedToo() throws Exception {
        MethodHandle wrapped = AgentNativeHooks.wrap(handle("blockingVoid", void.class), "fsync");
        assertEquals(MethodType.methodType(void.class, int.class), wrapped.type());

        var report = onVirtualThreadInARun(() -> {
            wrapped.invokeExact(15);
        });

        assertEquals("fsync", report.structuredViolations.get(0).attributes().get("call"), report::toString);
    }

    @Test
    void aCallOnAPlatformThreadIsNotJudged() throws Throwable {
        MethodHandle wrapped = AgentNativeHooks.wrap(handle("blockingNative", int.class), "rocksdb_get");
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectVirtualThreadNativeCarrierHold(true).build());
        AsyncTestContext.install(run);
        try {
            assertEquals(15, (int) wrapped.invokeExact(15));
        } finally {
            AsyncTestContext.uninstall();
        }
        assertFalse(run.virtualThreadNativeCarrierHoldDetector.analyze().hasIssues());
    }

    @Test
    void aDowncallIsNamedByWhereItsHandleWasMade() throws Exception {
        MethodHandle wrapped = AgentNativeHooks.downcall(handle("blockingNative", int.class), "Bindings.<clinit>:12");

        var report = onVirtualThreadInARun(() -> assertEquals(15, (int) wrapped.invokeExact(15)));

        assertEquals("downcall made at Bindings.<clinit>:12",
                report.structuredViolations.get(0).attributes().get("call"), report::toString);
    }

    @Test
    void theBootstrapLinksTheCallAtTheCallSitesType() throws Exception {
        CallSite site = AgentNativeHooks.nativeCall(LOOKUP, "blockingNative",
                MethodType.methodType(int.class, int.class), handle("blockingNative", int.class), "Db.get");
        assertEquals(MethodType.methodType(int.class, int.class), site.type());
        MethodHandle target = site.dynamicInvoker();

        var report = onVirtualThreadInARun(() -> assertEquals(15, (int) target.invokeExact(15)));

        assertEquals("Db.get", report.structuredViolations.get(0).attributes().get("call"), report::toString);
    }

    @Test
    void outsideARunAWrappedCallJustRuns() throws Throwable {
        MethodHandle wrapped = AgentNativeHooks.wrap(handle("blockingNative", int.class), "rocksdb_get");
        AtomicReference<Integer> got = new AtomicReference<>();
        Thread.ofVirtual().start(() -> {
            try {
                got.set((int) wrapped.invokeExact(1));
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - a failure shows as a null result
                got.set(null);
            }
        }).join();
        assertSame(1, got.get());
        assertTrue(AsyncTestContext.currentVirtualThreadNativeCarrierHoldDetector() == null);
    }
}
