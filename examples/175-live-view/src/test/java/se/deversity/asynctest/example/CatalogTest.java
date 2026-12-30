package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.UnmodifiableViewBackingMutationDetector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Test for Catalog.
 *
 * ========================================================================
 * DETECTOR: UnmodifiableViewBackingMutationDetector (DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
 * ========================================================================
 *
 * An unmodifiable list is a view: whoever holds the list behind it still changes what it shows.
 *
 * THE BUG:
 *   - Catalog.liveItems: the caller iterates the very list that add changes
 *
 * THE FIX:
 *   - Catalog.items: a copy, made under the lock add takes
 */
class CatalogTest {

    // -----------------------------------------------------------------------
    // Part 1: one caller at a time, both methods work.
    // -----------------------------------------------------------------------

    @Test
    void bothWorkSequentially() {
        var catalog = new Catalog();
        catalog.add("tea");

        assertEquals(List.of("tea"), catalog.liveItems());
        assertEquals(List.of("tea"), catalog.items());
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug.
    // -----------------------------------------------------------------------

    @Test
    void liveItems_throwWhenTheCatalogGrows() {
        var catalog = new Catalog();
        catalog.add("tea");
        catalog.add("milk");

        assertThrows(ConcurrentModificationException.class, () -> {
            for (String item : catalog.liveItems()) {
                catalog.add(item + " with honey");
            }
        });
        for (String item : catalog.items()) { // a copy does not mind
            catalog.add(item + " with sugar");
        }
    }

    @Test
    void liveItems_areReported() throws InterruptedException {
        var detector = new UnmodifiableViewBackingMutationDetector();
        var items = new ArrayList<>(List.of("tea"));
        var view = Collections.unmodifiableList(items);

        detector.recordBackingWrite(items);
        items.add("milk");
        var caller = new Thread(() -> {
            detector.recordViewRead(view, items);
            view.size();
        });
        caller.start();
        caller.join();

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("Collections.unmodifiableList", v.attributes().get("view"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH fails the test on a finding, so
    // a list() without its synchronized block turns it red.
    // -----------------------------------------------------------------------

    private final List<String> items = new ArrayList<>(List.of("tea"));
    private final List<String> view = Collections.unmodifiableList(items);

    private void rename(UnmodifiableViewBackingMutationDetector detector, String item) {
        synchronized (items) {
            detector.recordBackingWrite(items);
            items.set(0, item);
        }
    }

    private List<String> list(UnmodifiableViewBackingMutationDetector detector) {
        synchronized (items) {
            detector.recordViewRead(view, items);
            return List.copyOf(view);
        }
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION},
               failOn = FailOn.HIGH)
    void catalogUnderTheRunner() {
        var detector = AsyncTestContext.unmodifiableViewBackingMutationDetector();
        rename(detector, "tea of " + Thread.currentThread().getName());
        assertEquals(1, list(detector).size());
    }
}
