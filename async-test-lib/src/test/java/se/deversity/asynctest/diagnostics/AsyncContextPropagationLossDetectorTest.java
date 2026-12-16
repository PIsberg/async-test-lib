package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncContextPropagationLossDetectorTest {

    private static Map<String, Object> only(AsyncContextPropagationLossDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0).attributes();
    }

    private static void onThread(Runnable r) throws InterruptedException {
        Thread t = new Thread(r, "worker");
        t.start();
        t.join();
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new AsyncContextPropagationLossDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void aMissingValueOnTheWorkerFires() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        Object task = new Object();
        d.recordHandOff(task, "tenantId", "acme");
        onThread(() -> d.recordRead(task, "tenantId", null));
        var report = d.analyze();
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        Map<String, Object> a = only(d);
        assertEquals("contextLost", a.get("issue"));
        assertEquals("tenantId", a.get("key"));
        assertFalse(report.toString().contains("acme"), "a context value is never printed");
    }

    @Test
    void aDifferentValueOnTheWorkerIsStale() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        Object task = new Object();
        d.recordHandOff(task, "traceId", "t-1");
        onThread(() -> d.recordRead(task, "traceId", "t-0"));
        Map<String, Object> a = only(d);
        assertEquals("contextStale", a.get("issue"));
        assertFalse(d.analyze().toString().contains("t-0"));
    }

    @Test
    void theSameValueIsSilent() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        Object task = new Object();
        d.recordHandOff(task, "tenantId", "acme");
        onThread(() -> d.recordRead(task, "tenantId", new String("acme")));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aKeyTheParentDidNotHaveIsIgnored() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        Object task = new Object();
        d.recordHandOff(task, "tenantId", null);
        onThread(() -> {
            d.recordRead(task, "tenantId", null);
            d.recordRead(task, "userId", null);
        });
        d.recordRead(new Object(), "tenantId", null);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aTaskThatNeverReadsIsSilent() {
        var d = new AsyncContextPropagationLossDetector();
        d.recordHandOff(new Object(), "requestId", "r-1");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aThreadLocalIsReadOnBothSides() throws Exception {
        var d = new AsyncContextPropagationLossDetector();
        ThreadLocal<String> tenant = new ThreadLocal<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            tenant.set("acme");
            Object task = new Object();
            d.recordThreadLocalHandOff(task, "tenant", tenant);
            pool.submit(() -> d.recordThreadLocalRead(task, "tenant", tenant)).get(10, TimeUnit.SECONDS);
        } finally {
            tenant.remove();
            pool.shutdownNow();
        }
        assertEquals("contextLost", only(d).get("issue"));
    }

    @Test
    void anInheritableThreadLocalOnAPreWarmedPoolIsStale() throws Exception {
        var d = new AsyncContextPropagationLossDetector();
        InheritableThreadLocal<String> tenant = new InheritableThreadLocal<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            tenant.set("first");
            pool.submit(() -> { }).get(10, TimeUnit.SECONDS);   // the worker inherits "first"
            tenant.set("second");
            Object task = new Object();
            d.recordThreadLocalHandOff(task, "tenant", tenant);
            pool.submit(() -> d.recordThreadLocalRead(task, "tenant", tenant)).get(10, TimeUnit.SECONDS);
        } finally {
            tenant.remove();
            pool.shutdownNow();
        }
        assertEquals("contextStale", only(d).get("issue"));
    }

    @Test
    void aPropagatingWrapperIsSilent() throws Exception {
        var d = new AsyncContextPropagationLossDetector();
        ThreadLocal<String> tenant = new ThreadLocal<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            tenant.set("acme");
            Object task = new Object();
            d.recordThreadLocalHandOff(task, "tenant", tenant);
            String captured = tenant.get();
            pool.submit(() -> {
                tenant.set(captured);                  // what a propagating wrapper does
                try {
                    d.recordThreadLocalRead(task, "tenant", tenant);
                } finally {
                    tenant.remove();
                }
            }).get(10, TimeUnit.SECONDS);
        } finally {
            tenant.remove();
            pool.shutdownNow();
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void findingsAreGroupedByKeyAndCounted() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        for (int i = 0; i < 3; i++) {
            Object task = new Object();
            d.recordHandOff(task, "tenantId", "acme");
            onThread(() -> {
                d.recordRead(task, "tenantId", null);
                d.recordRead(task, "tenantId", null);
            });
        }
        Map<String, Object> a = only(d);
        assertEquals(6, a.get("count"));
        assertEquals(3, a.get("tasks"));
        assertEquals(d.analyze().violations, d.analyze().violations);
    }

    @Test
    void nullsAndReset() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        d.recordHandOff(null, "k", "v");
        d.recordHandOff(new Object(), null, "v");
        d.recordRead(null, "k", null);
        d.recordThreadLocalHandOff(new Object(), "k", null);
        d.recordThreadLocalRead(new Object(), "k", null);
        Object task = new Object();
        d.recordHandOff(task, "k", "v");
        onThread(() -> d.recordRead(task, null, null));
        assertFalse(d.analyze().hasIssues());
        onThread(() -> d.recordRead(task, "k", null));
        assertTrue(d.analyze().hasIssues());
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aTaskIsNotRetained() throws InterruptedException {
        var d = new AsyncContextPropagationLossDetector();
        AbstractInstanceDetectorTest.assertNotRetained(o -> {
            d.recordHandOff(o, "tenantId", "acme");
            d.recordRead(o, "tenantId", null);
        });
        assertTrue(d.analyze().hasIssues(), "the finding outlives the task it names");
    }
}
