package se.deversity.asynctest;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.slf4j.helpers.BasicMDCAdapter;
import org.slf4j.helpers.NOPMDCAdapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The agent feed of {@code ASYNC_CONTEXT_PROPAGATION_LOSS} (#2187), driven through the hooks the
 * agent weaves: a task handed to an executor that reads an MDC key or an inheritable thread-local
 * and finds its submitter's value missing or different is reported; a task that restores or
 * writes the context itself, and a plain thread-local, are not.
 */
class AgentContextHooksTest {

    private ExecutorService pool;

    /** The test class path has no SLF4J provider; slf4j-api's BasicMDCAdapter gives MDC a memory. */
    @BeforeAll
    static void giveTheMdcAMemory() throws ReflectiveOperationException {
        if (MDC.getMDCAdapter() instanceof NOPMDCAdapter) {
            Field adapter = MDC.class.getDeclaredField("MDC_ADAPTER");
            adapter.setAccessible(true);
            adapter.set(null, new BasicMDCAdapter());
        }
    }

    @BeforeEach
    void install() throws Exception {
        MDC.clear();
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectAsyncContextPropagationLoss(true).build()));
        // Started before the submitter has any context, so the worker inherited none.
        pool = Executors.newSingleThreadExecutor();
        pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void uninstall() throws InterruptedException {
        MDC.clear();
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
        AsyncTestContext.uninstall();
    }

    private static boolean reported() {
        return AsyncTestContext.asyncContextPropagationLossDetector().analyze().hasIssues();
    }

    private Object handOver(Supplier<Object> task) throws Exception {
        return AgentConcurrencyUtilHooks.supplyAsync(task, pool).get(10, TimeUnit.SECONDS);
    }

    /** What a woven {@code MDC.get(key)} does: the hook, then the call. */
    private static String wovenMdcGet(String key) {
        AgentContextHooks.mdcRead(key);
        return MDC.get(key);
    }

    @Test
    void anMdcKeyTheTaskFindsMissingIsReported() throws Exception {
        MDC.put("tenantId", "acme");
        Object seen = handOver(() -> String.valueOf(wovenMdcGet("tenantId")));
        assertEquals("null", seen);
        assertTrue(reported(), "the submitter had tenantId and the pooled task found nothing");
    }

    @Test
    void anMdcCopiedIntoTheTaskIsNotReported() throws Exception {
        MDC.put("tenantId", "acme");
        Map<String, String> copy = MDC.getCopyOfContextMap();
        handOver(() -> {
            AgentContextHooks.mdcReplaced();
            MDC.setContextMap(copy);
            return wovenMdcGet("tenantId");
        });
        assertFalse(reported(), "the task restored its submitter's MDC before reading it");
    }

    @Test
    void anMdcKeyTheTaskPutItselfIsNotJudged() throws Exception {
        MDC.put("tenantId", "acme");
        handOver(() -> {
            AgentContextHooks.mdcWritten("tenantId");
            MDC.put("tenantId", "batch");
            return wovenMdcGet("tenantId");
        });
        assertFalse(reported(), "the task chose its own tenant before reading it");
    }

    @Test
    void anMdcKeyTheSubmitterNeverHadIsNotReported() throws Exception {
        MDC.put("requestId", "r-1");
        handOver(() -> wovenMdcGet("tenantId"));
        assertFalse(reported(), "the submitter had no tenantId, so nothing was lost");
    }

    @Test
    void anInheritableValueAPooledWorkerInheritedLongAgoIsReported() throws Exception {
        InheritableThreadLocal<String> tenant = new InheritableThreadLocal<>();
        AgentConcurrencyUtilHooks.threadLocalSet(tenant, "old");
        ExecutorService inherited = Executors.newSingleThreadExecutor();
        try {
            inherited.submit(() -> { }).get(10, TimeUnit.SECONDS); // the worker inherits "old"
            AgentConcurrencyUtilHooks.threadLocalSet(tenant, "acme");
            Object seen = AgentConcurrencyUtilHooks.supplyAsync(
                    () -> AgentConcurrencyUtilHooks.threadLocalGet(tenant), inherited).get(10, TimeUnit.SECONDS);
            assertEquals("old", seen);
            assertTrue(reported(), "the worker read the tenant it inherited at creation, not the submitter's");
        } finally {
            AgentConcurrencyUtilHooks.threadLocalRemove(tenant);
            inherited.shutdownNow();
        }
    }

    @Test
    void anInheritableTheTaskSetItselfIsNotJudged() throws Exception {
        InheritableThreadLocal<String> tenant = new InheritableThreadLocal<>();
        AgentConcurrencyUtilHooks.threadLocalSet(tenant, "acme");
        try {
            handOver(() -> {
                AgentConcurrencyUtilHooks.threadLocalSet(tenant, "acme-propagated");
                return AgentConcurrencyUtilHooks.threadLocalGet(tenant);
            });
            assertFalse(reported(), "the task set the inheritable itself before reading it");
        } finally {
            AgentConcurrencyUtilHooks.threadLocalRemove(tenant);
        }
    }

    @Test
    void aPlainThreadLocalIsNeverJudged() throws Exception {
        ThreadLocal<String> perThreadCache = new ThreadLocal<>();
        AgentConcurrencyUtilHooks.threadLocalSet(perThreadCache, "submitter's");
        try {
            handOver(() -> AgentConcurrencyUtilHooks.threadLocalGet(perThreadCache));
            assertFalse(reported(), "a plain thread-local differs per thread by design");
        } finally {
            AgentConcurrencyUtilHooks.threadLocalRemove(perThreadCache);
        }
    }

    @Test
    void aRemovedInheritableIsNoLongerHandedOver() throws Exception {
        InheritableThreadLocal<String> tenant = new InheritableThreadLocal<>();
        AgentConcurrencyUtilHooks.threadLocalSet(tenant, "acme");
        AgentConcurrencyUtilHooks.threadLocalRemove(tenant);
        handOver(() -> AgentConcurrencyUtilHooks.threadLocalGet(tenant));
        assertFalse(reported(), "the submitter removed its tenant before handing the task over");
    }

    /** ScopedValue is final API from JDK 25 (JEP 506); the library, built for 21, reaches it by reflection. */
    private static Class<?> scopedValueType() throws ClassNotFoundException {
        assumeTrue(Runtime.version().feature() >= 25, "ScopedValue is final API from JDK 25; this JDK is "
                + Runtime.version());
        return Class.forName("java.lang.ScopedValue");
    }

    /** {@return the carrier {@code ScopedValue.where(value, bound)} returns, after the hook a woven where calls} */
    private static Object wovenWhere(Class<?> type, Object value, Object bound) throws ReflectiveOperationException {
        AgentContextHooks.scopedValueBound(value);
        return type.getMethod("where", type, Object.class).invoke(null, value, bound);
    }

    /** {@return what a woven {@code value.orElse("default")} returns, after its hook} */
    private static Object wovenOrElse(Class<?> type, Object value) {
        AgentContextHooks.scopedValueRead(value);
        try {
            return type.getMethod("orElse", Object.class).invoke(value, "default");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Runs {@code body} with the carrier's bindings in place, as {@code Carrier.run} does. */
    private static void runWhere(Object carrier, Runnable body) throws ReflectiveOperationException {
        carrier.getClass().getMethod("run", Runnable.class).invoke(carrier, body);
    }

    @Test
    void aScopedValueTheTaskFindsUnboundIsReported() throws Exception {
        Class<?> type = scopedValueType();
        Object tenant = type.getMethod("newInstance").invoke(null);
        Object[] seen = new Object[1];
        runWhere(wovenWhere(type, tenant, "acme"), () -> {
            try {
                seen[0] = handOver(() -> wovenOrElse(type, tenant));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals("default", seen[0]);
        assertTrue(reported(), "the submitter had the tenant bound and the pooled task fell back to the default");
    }

    @Test
    void aScopedValueTheTaskBindsItselfIsNotJudged() throws Exception {
        Class<?> type = scopedValueType();
        Object tenant = type.getMethod("newInstance").invoke(null);
        runWhere(wovenWhere(type, tenant, "acme"), () -> {
            try {
                handOver(() -> {
                    Object[] inner = new Object[1];
                    try {
                        runWhere(wovenWhere(type, tenant, "acme"), () -> inner[0] = wovenOrElse(type, tenant));
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                    }
                    return inner[0];
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertFalse(reported(), "the task bound the tenant itself before reading it");
    }
}
