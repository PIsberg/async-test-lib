package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A cleaning action that holds the object it was registered for, and one that does not (#2324). */
class CleanerSelfReferenceLeakDetectorTest {

    /** An object with a handle to free, and every way to write its action wrong. */
    private static class Window {
        final long handle = 7;

        void free() {
            assertEquals(7, handle);
        }

        Runnable lambdaOverAField() {
            return () -> assertEquals(7, this.free0());
        }

        private long free0() {
            return handle;
        }

        Runnable methodReference() {
            return this::free;
        }

        Runnable innerClass() {
            class Freeing implements Runnable {
                @Override
                public void run() {
                    free();
                }
            }
            return new Freeing();
        }

        Runnable lambdaOverALocal() {
            long copy = handle;
            return () -> assertEquals(7, copy);
        }

        static Runnable nested(Runnable inner) {
            return () -> inner.run();
        }
    }

    /** The action the documentation of Cleaner asks for. */
    private record Freeing(long handle) implements Runnable {
        @Override
        public void run() {
            assertEquals(7, handle);
        }
    }

    /** An action whose field may be cleared. */
    private static class Owned implements Runnable {
        Object owner;

        Owned(Object owner) {
            this.owner = owner;
        }

        @Override
        public void run() { }
    }

    private static final class OwnedFurther extends Owned {
        OwnedFurther(Object owner) {
            super(owner);
        }
    }

    /** Something the action shares with the object, and through which it can be reached for now. */
    private static final class Pool {
        Object idle;
        final Object[] all = new Object[1];
        final List<Object> listed = new java.util.ArrayList<>();
    }

    private record PoolAction(Pool pool) implements Runnable {
        @Override
        public void run() { }
    }

    /** Links of a chain, each {@code final}. */
    private record Link(Object next) implements Runnable {
        @Override
        public void run() { }
    }

    private final CleanerSelfReferenceLeakDetector detector = new CleanerSelfReferenceLeakDetector();
    private final Window window = new Window();

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private String pathOf(Runnable action) {
        detector.recordRegistration(window, action);
        assertEquals(1, findings().size(), findings()::toString);
        return String.valueOf(findings().get(0).attributes().get("path"));
    }

    private void assertSilent(Runnable action) {
        detector.recordRegistration(window, action);
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aLambdaOverAFieldHoldsThis() {
        detector.recordRegistration(window, window.lambdaOverAField());

        Violation v = findings().get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("lambda in CleanerSelfReferenceLeakDetectorTest$Window", v.attributes().get("action"));
        assertTrue(v.message().contains("of a CleanerSelfReferenceLeakDetectorTest$Window holds that object itself"), v::message);
        assertTrue(v.message().contains("at CleanerSelfReferenceLeakDetectorTest.aLambdaOverAFieldHoldsThis("), v::message);
        assertEquals(1, v.sites().size());
        assertTrue(detector.analyze().toString().contains("static nested class"), "the report names the fix");
    }

    @Test
    void soDoAMethodReferenceAnInnerClassAndAnActionInsideAnother() {
        assertTrue(pathOf(window.methodReference()).startsWith("action."));
        assertEquals(1, new CountedRun(window, window.innerClass()).found());
        assertEquals(1, new CountedRun(window, Window.nested(window.methodReference())).found());
        assertEquals(1, new CountedRun(window, new Link(window)).found());
    }

    private record CountedRun(Object registered, Runnable action) {
        int found() {
            var own = new CleanerSelfReferenceLeakDetector();
            own.recordRegistration(registered, action);
            return own.analyze().violations.size();
        }
    }

    @Test
    void anActionThatHoldsOnlyTheHandleIsSilent() {
        assertSilent(new Freeing(window.handle));
        assertSilent(window.lambdaOverALocal());
        assertSilent(() -> { });
        WeakReference<Window> weak = new WeakReference<>(window);
        assertSilent(() -> assertTrue(weak.get() != null || weak.get() == null));
    }

    @Test
    void anActionThatIsAWeakReferenceToTheObjectIsSilent() {
        class Weakly extends WeakReference<Window> implements Runnable {
            Weakly(Window window) {
                super(window);
            }

            @Override
            public void run() { }
        }
        assertSilent(new Weakly(window));
    }

    @Test
    void anActionThatIsTheObjectHoldsItself() {
        Runnable itself = new Freeing(7);
        detector.recordRegistration(itself, itself);

        assertEquals("action", findings().get(0).attributes().get("path"));
    }

    @Test
    void aFieldOfTheActionThatIsStillSetIsReported() {
        assertEquals("action.owner", pathOf(new OwnedFurther(window)));
    }

    @Test
    void oneThatWasClearedIsSilent() {
        Owned action = new Owned(window);
        detector.recordRegistration(window, action);
        action.owner = null;

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void whatThePathCanLoseLaterIsNotFollowed() {
        Pool pool = new Pool();
        pool.idle = window;
        pool.all[0] = window;
        pool.listed.add(window);

        assertSilent(new PoolAction(pool)); // the pool lets go of it when it is lent
    }

    @Test
    void aPathIsFollowedFourFieldsDeepAndNoFurther() {
        assertEquals("action.next.next.next.next", pathOf(new Link(new Link(new Link(new Link(window))))));
        assertEquals(0, new CountedRun(window, new Link(new Link(new Link(new Link(new Link(window)))))).found());
    }

    @Test
    void theShortestPathIsNamedAndACycleEnds() {
        Owned action = new Owned(null);
        action.owner = action;
        assertSilent(action);
        assertEquals("action.next", pathOf(new Link(window)));
    }

    @Test
    void manyRegistrationsAtOnePlaceAreOneFinding() {
        for (int i = 0; i < 3; i++) {
            Window each = new Window();
            detector.recordRegistration(each, each.methodReference());
        }

        assertEquals(3L, findings().get(0).attributes().get("times"));
        assertEquals(1, findings().size());
    }

    @Test
    void missingArgumentsAreIgnored() {
        detector.recordRegistration(null, () -> { });
        detector.recordRegistration(window, null);

        assertFalse(detector.analyze().hasIssues());
        assertFalse(detector.analyze().toString().isBlank());
    }

    /** What the finding claims, on this JDK: the one action never runs, and the detector does not stop the other. */
    @Test
    void theCleanerRunsOnlyTheActionThatDoesNotHoldItsObject() throws InterruptedException {
        AtomicBoolean heldRan = new AtomicBoolean();
        AtomicBoolean clearedRan = new AtomicBoolean();
        Cleaner cleaner = Cleaner.create();
        registerAndDrop(cleaner, heldRan, clearedRan);
        for (int i = 0; i < 500 && !clearedRan.get(); i++) {
            System.gc();
            Thread.sleep(10);
        }

        assertTrue(clearedRan.get(), "the detector may not keep what the program let go of");
        assertFalse(heldRan.get(), "it holds its own object");
        assertEquals(1, findings().size(), findings()::toString);
    }

    private void registerAndDrop(Cleaner cleaner, AtomicBoolean heldRan, AtomicBoolean clearedRan) {
        Window held = new Window();
        Runnable holding = () -> {
            held.free();
            heldRan.set(true);
        };
        detector.recordRegistration(held, holding);
        cleaner.register(held, holding);

        Window dropped = new Window();
        Owned clearing = new Owned(dropped) {
            @Override
            public void run() {
                clearedRan.set(true);
            }
        };
        detector.recordRegistration(dropped, clearing);
        cleaner.register(dropped, clearing);
        clearing.owner = null;
    }
}
