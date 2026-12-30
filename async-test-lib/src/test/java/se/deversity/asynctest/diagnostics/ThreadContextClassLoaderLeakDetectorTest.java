package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A task that leaves the context class loader of its thread changed, and one that puts it back (#2326). */
class ThreadContextClassLoaderLeakDetectorTest {

    /** A class loader of a plugin, say. */
    private static final class PluginLoader extends ClassLoader {
        PluginLoader(String name) {
            super(name, ThreadContextClassLoaderLeakDetectorTest.class.getClassLoader());
        }
    }

    private static final class NamelessLoader extends ClassLoader {
    }

    private final ThreadContextClassLoaderLeakDetector detector = new ThreadContextClassLoaderLeakDetector();
    private final Thread me = Thread.currentThread();
    private final ClassLoader original = me.getContextClassLoader();
    private final ClassLoader plugin = new PluginLoader("reports");

    @AfterEach
    void putBack() {
        me.setContextClassLoader(original);
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Violation theFinding() {
        assertEquals(1, findings().size(), findings()::toString);
        return findings().get(0);
    }

    private void setWoven(ClassLoader loader) {
        me.setContextClassLoader(loader);
        ThreadContextClassLoaderLeakDetector.loaderSet();
    }

    @Test
    void aLoaderLeftOnTheThreadIsReported() {
        detector.recordTaskStart();
        me.setContextClassLoader(plugin);
        detector.recordTaskEnd();

        Violation v = theFinding();
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("ThreadContextClassLoaderLeakDetectorTest$PluginLoader 'reports'", v.attributes().get("after"));
        assertEquals(me.getName(), v.attributes().get("thread"));
        assertTrue(v.message().startsWith("A task left the context class loader"), v::message);
        assertTrue(detector.analyze().toString().contains("finally"), "the report names the fix");
    }

    @Test
    void oneThatIsPutBackIsSilent() {
        detector.recordTaskStart();
        ClassLoader before = me.getContextClassLoader();
        me.setContextClassLoader(plugin);
        me.setContextClassLoader(before);
        detector.recordTaskEnd();

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().toString().isBlank());
    }

    @Test
    void aTaskThatThrowsIsJudgedToo() {
        assertThrows(IllegalStateException.class, () -> {
            detector.recordTaskStart();
            try {
                me.setContextClassLoader(plugin);
                throw new IllegalStateException("half way");
            } finally {
                detector.recordTaskEnd();
            }
        });

        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void theCallThatSetItIsNamed() {
        detector.taskStarts(new Object(), true);
        setWoven(plugin);
        detector.taskEnds();

        Violation v = theFinding();
        assertTrue(v.message().startsWith("A task (Object) left"), v::message);
        assertTrue(v.message().contains("since ThreadContextClassLoaderLeakDetectorTest."), v::message);
        assertEquals(1, v.sites().size());
    }

    @Test
    void oneTaskOnManyThreadsIsOneFinding() throws InterruptedException {
        Runnable task = () -> { };
        for (int i = 0; i < 3; i++) {
            Thread worker = new Thread(() -> {
                detector.taskStarts(task, true);
                Thread.currentThread().setContextClassLoader(new PluginLoader("reports"));
                detector.taskEnds();
            });
            worker.start();
            worker.join();
        }

        assertEquals(3L, theFinding().attributes().get("times"));
        assertEquals("A task (lambda in ThreadContextClassLoaderLeakDetectorTest)", theFinding().attributes().get("task"));
    }

    @Test
    void onAThreadThatMayRunNothingElseItTakesTheNextTaskToSeeIt() {
        detector.taskStarts("The first", false);
        setWoven(plugin);
        detector.taskEnds();
        assertTrue(findings().isEmpty(), "the thread may end here: " + findings());

        detector.taskStarts("The second", false);
        detector.taskEnds();
        assertEquals("The first", theFinding().attributes().get("task"));

        detector.taskStarts("The third", false);
        detector.taskEnds();
        assertEquals(1L, theFinding().attributes().get("times"), "one task left it once");
    }

    @Test
    void anExecutorThatPutsItBackItselfIsSilent() {
        detector.taskStarts("The first", false);
        setWoven(plugin);
        detector.taskEnds();
        me.setContextClassLoader(original); // what an afterExecute may do
        detector.taskStarts("The second", false);
        detector.taskEnds();

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aTaskRunInsideAnotherIsReportedOnceAndAsTheInnerOne() {
        detector.taskStarts("The outer", true);
        detector.taskStarts("The inner", false);
        setWoven(plugin);
        detector.taskEnds();
        detector.taskEnds();

        assertEquals("The inner", theFinding().attributes().get("task"));
    }

    @Test
    void anOuterTaskThatPutsBackWhatTheInnerOneLeftIsNotReported() {
        detector.taskStarts("The outer", true);
        detector.taskStarts("The inner", true);
        setWoven(plugin);
        detector.taskEnds();
        setWoven(original);
        detector.taskEnds();

        assertEquals("The inner", theFinding().attributes().get("task"));
    }

    @Test
    void aMissingLoaderIsALeakLikeAnyOther() {
        detector.recordTaskStart();
        me.setContextClassLoader(null);
        detector.recordTaskEnd();

        assertEquals("none", theFinding().attributes().get("after"));
    }

    @Test
    void aLoaderWithoutANameIsCalledByItsClass() {
        detector.recordTaskStart();
        me.setContextClassLoader(new NamelessLoader());
        detector.recordTaskEnd();

        assertEquals("ThreadContextClassLoaderLeakDetectorTest$NamelessLoader", theFinding().attributes().get("after"));
    }

    @Test
    void callsOutsideATaskAndAnEndWithoutAStartAreIgnored() {
        setWoven(plugin);
        detector.recordTaskEnd();
        var other = new ThreadContextClassLoaderLeakDetector();
        detector.recordTaskStart();
        setWoven(original);
        other.recordTaskEnd();
        assertFalse(other.analyze().hasIssues());

        me.setContextClassLoader(plugin);
        detector.recordTaskEnd();
        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
