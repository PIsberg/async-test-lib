package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The per-thread static-initializer depth that keeps those accesses out of the record (#1616). */
class ClassInitHooksTest {

    @Test
    void aThreadIsInsideBetweenEnteredAndExited() {
        assertFalse(ClassInitHooks.inside(), "before entered()");
        ClassInitHooks.entered();
        try {
            assertTrue(ClassInitHooks.inside(), "after entered()");
            ClassInitHooks.entered();
            ClassInitHooks.exited();
            assertTrue(ClassInitHooks.inside(), "a nested initializer returned; the outer one has not");
        } finally {
            ClassInitHooks.exited();
        }
        assertFalse(ClassInitHooks.inside(), "after the matching exited()");
    }

    @Test
    void anotherThreadInsideDoesNotMarkThisOne() throws InterruptedException {
        Thread other = new Thread(ClassInitHooks::entered);
        other.start();
        other.join();
        assertFalse(ClassInitHooks.inside(), "only the thread that entered is inside");
    }

    @Test
    void aThreadLeftInsideByAnExceptionRecovers() {
        // An exception thrown out of a static initializer skips exited(). No <clinit> is on this
        // test's stack, so the check against the real stack must clear the mark; without it, every
        // later access on the thread would go unrecorded.
        ClassInitHooks.entered();
        boolean stillInside = true;
        for (int i = 0; i < ClassInitHooks.RECHECK_EVERY && stillInside; i++) {
            stillInside = ClassInitHooks.inside();
        }
        assertFalse(stillInside, "the mark outlived the initializer that set it");
        assertFalse(ClassInitHooks.inside(), "and stays cleared");
    }
}
