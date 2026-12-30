package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A class loader threads share that locks itself for each class (#2329). */
class NonParallelCapableClassLoaderDetectorTest {

    private final NonParallelCapableClassLoaderDetector detector = new NonParallelCapableClassLoaderDetector();

    @AfterEach
    void clear() {
        HeldLocks.clear();
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    /** Asks another loader for what it does not find, as a plugin's asks the one it depends on. */
    private class Asking extends ClassLoader {
        ClassLoader next;

        Asking(String name) {
            super(name, null);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            ClassLoader asked = next;
            if (asked == null) {
                throw new ClassNotFoundException(name);
            }
            load(asked, name);
            throw new ClassNotFoundException(name);
        }
    }

    /** Registered, and so is its superclass, which is the JDK's. */
    private static final class Registered extends URLClassLoader {
        static final boolean DONE = ClassLoader.registerAsParallelCapable();

        Registered() {
            super(new URL[0], null);
        }
    }

    private static class Unregistered extends URLClassLoader {
        Unregistered() {
            super(new URL[0], null);
        }
    }

    /** Asks to be registered, and is not: its superclass did not. */
    private static final class InVain extends Unregistered {
        static final boolean DONE = ClassLoader.registerAsParallelCapable();
    }

    private void load(ClassLoader loader, String name) {
        detector.enterLoad(loader);
        try {
            loader.loadClass(name);
        } catch (ClassNotFoundException expected) {
            // none of these finds anything; which lock it takes to look is the question
        } finally {
            detector.exitLoad();
        }
    }

    private void loadOnTwoThreads(ClassLoader loader) throws InterruptedException {
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> load(loader, "com.example.Missing"));
            thread.start();
            thread.join();
        }
    }

    @Test
    void oneThatTwoThreadsLoadWithIsReported() throws InterruptedException {
        loadOnTwoThreads(new Unregistered());

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals("sharedLoader", v.attributes().get("issue"));
        assertEquals(2, v.attributes().get("threads"));
        assertTrue(v.message().contains("a Unregistered, at NonParallelCapableClassLoaderDetectorTest.load("), v::message);
        assertTrue(detector.analyze().toString().contains("registerAsParallelCapable"), "the report names the fix");
    }

    @Test
    void oneWhoseSuperclassDidNotRegisterIsToo() throws InterruptedException {
        loadOnTwoThreads(new InVain());

        assertFalse(InVain.DONE, "the JDK refused");
        assertEquals("InVain", findings().get(0).attributes().get("loader"));
    }

    @Test
    void aRegisteredOneAndTheJdksAreSilent() throws InterruptedException {
        loadOnTwoThreads(new Registered());
        loadOnTwoThreads(new URLClassLoader(new URL[0], null));
        loadOnTwoThreads(ClassLoader.getSystemClassLoader());

        assertTrue(Registered.DONE);
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void oneThatOneThreadLoadsWithIsSilent() {
        ClassLoader loader = new Unregistered();
        load(loader, "com.example.Missing");
        load(loader, "com.example.Another");

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void twoThatAskEachOtherAreReportedAsAPair() {
        Asking orders = new Asking("orders");
        Asking stock = new Asking("stock");
        askBothWays(orders, stock);

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("Asking \"orders\" and Asking \"stock\"", v.attributes().get("loader"));
        assertTrue(v.message().contains("wait for each other for good"), v::message);
        assertTrue(v.sites().stream().allMatch(site -> site.className().startsWith("se.deversity.")),
                () -> "the places are in the program: " + v.sites());
    }

    /** From each side in turn, with the way back closed: one thread is enough to see the two orders. */
    private void askBothWays(Asking one, Asking other) {
        one.next = other;
        load(one, "com.example.Missing");
        one.next = null;
        other.next = one;
        load(other, "com.example.Missing");
        other.next = null;
    }

    @Test
    void oneWayIsAnOrder() {
        Asking orders = new Asking("orders");
        orders.next = new Asking("stock");
        load(orders, "com.example.Missing");
        load(orders, "com.example.Missing");

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void oneThatAsksBeforeItLocksHoldsNobodyUp() {
        class AskingFirst extends Asking {
            AskingFirst(String name) {
                super(name);
            }

            @Override
            public Class<?> loadClass(String name) throws ClassNotFoundException {
                return findClass(name);
            }
        }
        askBothWays(new AskingFirst("orders"), new AskingFirst("stock"));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void askingBackWhatTheThreadHoldsIsNoOrder() {
        Asking orders = new Asking("orders");
        Asking stock = new Asking("stock");
        orders.next = stock;
        stock.next = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                orders.next = null;
                load(orders, name); // this thread came through orders and has its lock
                throw new ClassNotFoundException(name);
            }
        };
        load(orders, "com.example.Missing");

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void bothWaysUnderOneLockCannotMeet() {
        ReentrantLock plugins = new ReentrantLock();
        Asking orders = new Asking("orders");
        Asking stock = new Asking("stock");
        plugins.lock();
        HeldLocks.acquired(plugins);
        askBothWays(orders, stock);
        assertTrue(findings().isEmpty(), findings()::toString);

        HeldLocks.released(plugins);
        plugins.unlock();
        askBothWays(orders, stock);
        assertEquals(1, findings().size(), "now without it: " + findings());
    }
}
