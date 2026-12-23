package se.deversity.asynctest.runner;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RunOverlap#overlappedNow()} is what the telemetry drain thread asks before attributing a
 * thread no run owns (#2096). It must answer like {@link RunOverlap#overlapped()} without the lock,
 * stay true once another run has entered, and freeze at exit: the drain keeps delivering a run's
 * events after it exited, and a count of runs in progress then reads a different run as this one.
 */
class RunOverlapTest {

    @Test
    void aLoneRunHasNotOverlappedBeforeOrAfterItExits() {
        RunOverlap run = RunOverlap.enter();
        try {
            assertFalse(run.overlappedNow(), "no other run entered");
        } finally {
            run.exit();
        }
        assertFalse(run.overlappedNow(), "frozen at exit, so its last flush is still attributed");
        assertFalse(run.overlapped());
    }

    @Test
    void anOverlapStaysAfterTheOtherRunLeftAndAfterThisOneExits() {
        RunOverlap first = RunOverlap.enter();
        try {
            RunOverlap second = RunOverlap.enter();
            assertTrue(second.overlappedNow(), "entered while the first was in progress");
            assertTrue(first.overlappedNow(), "the second entered during the first");
            second.exit();
            assertTrue(first.overlappedNow(),
                    "the second has left, and the first is alone again, but events it published "
                            + "during the overlap may still be in the drain");
        } finally {
            first.exit();
        }
        RunOverlap later = RunOverlap.enter();
        try {
            assertTrue(first.overlappedNow(), "frozen at exit: a later run is not this one's stranger");
            assertFalse(later.overlappedNow(), "the later run started alone");
        } finally {
            later.exit();
        }
        assertTrue(first.overlapped());
    }
}
