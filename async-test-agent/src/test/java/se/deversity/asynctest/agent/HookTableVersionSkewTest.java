package se.deversity.asynctest.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import se.deversity.asynctest.agent.CollectionAccessWeaver.Entry;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A substitution table that names a hook the library on the class path does not have, or has in
 * another shape, is refused while it is built (#2333).
 *
 * <p>An agent and a library of different versions are the case. Without the refusal the weaver emits
 * the call anyway, and it surfaces as a {@code NoSuchMethodError} or a {@code VerifyError} inside the
 * user's own class, which names neither jar.
 */
class HookTableVersionSkewTest {

    /** The library's side: one well-formed hook of each kind, and one of each that is not. */
    @SuppressWarnings("unused")
    public static final class Hooks {
        public static boolean offer(Queue<?> queue, Object element) {
            return true;
        }

        public static boolean offerUnder(Queue<?> queue, Object element, Object monitor) {
            return true;
        }

        public static boolean offer(Queue<?> queue, Object element, String place) {
            return true;
        }

        public static void clear(Queue<?> queue) {
        }

        public static Object poll(Queue<?> queue) {
            return null;
        }

        public static void poll(Queue<?> queue, String place) {
        }

        public static Object peek(Queue<?> queue) {
            return null;
        }

        public static void dropped(boolean result) {
        }

        public static boolean droppedButReturns(boolean result) {
            return result;
        }

        public static boolean tested(boolean result) {
            return result;
        }

        public static void testedButReturnsNothing(boolean result) {
        }

        public static void backEdge() {
        }

        public static boolean backEdgeThatReturns() {
            return true;
        }

        public void backEdgeOfAnInstance() {
        }
    }

    private static final Entry OFFER = Entry.call(Queue.class, "offer", "offer", Object.class);
    private static final Entry POLL = Entry.call(Queue.class, "poll", "poll");
    private static final Entry PEEK = Entry.call(Queue.class, "peek", "peek");
    private static final Entry CLEAR = Entry.call(Queue.class, "clear", "clear");

    @Test
    @DisplayName("a table whose every hook is there and well-formed is built")
    void aMatchingLibraryIsAccepted() throws Exception {
        assertEquals(5, tableOf(OFFER, OFFER.whenSynchronized("offerUnder"), OFFER.whenResultDiscarded("dropped"),
                OFFER.whenResultTested("tested").whenInsideLoop("backEdge"), OFFER.namingItsPlace()).size());
    }

    @Test
    @DisplayName("a missing hook of any kind is refused, naming the hook and the skew")
    void aMissingHookIsRefused() {
        assertSkew("no hook offerNow for java.util.Queue.offer",
                Entry.call(Queue.class, "offer", "offerNow", Object.class));
        assertSkew("offerUnderLock for java.util.Queue.offer", OFFER.whenSynchronized("offerUnderLock"));
        assertSkew("droppedNow(boolean) for java.util.Queue.offer", OFFER.whenResultDiscarded("droppedNow"));
        assertSkew("testedNow(boolean) for java.util.Queue.offer", OFFER.whenResultTested("testedNow"));
        assertSkew("backEdgeNow() for java.util.Queue.offer", OFFER.whenInsideLoop("backEdgeNow"));
        assertSkew("peek taking the place of the call for java.util.Queue.peek", PEEK.namingItsPlace());
    }

    @Test
    @DisplayName("a hook that would leave the operand stack in another shape is refused")
    void aMisshapenHookIsRefused() {
        assertRefused("must return void: it stands in for a POP", OFFER.whenResultDiscarded("droppedButReturns"));
        assertRefused("must return the boolean it is given", OFFER.whenResultTested("testedButReturnsNothing"));
        assertRefused("must be static and return void", OFFER.whenInsideLoop("backEdgeThatReturns"));
        assertRefused("must be static and return void", OFFER.whenInsideLoop("backEdgeOfAnInstance"));
        assertRefused("must return java.lang.Object, as the hook it stands in for", POLL.namingItsPlace());
    }

    @Test
    @DisplayName("a row that asks for a variant its result or its other variants rule out is refused")
    void anImpossibleRowIsRefused() {
        assertRefused("needs a category-1 result, not void", CLEAR.whenResultDiscarded("dropped"));
        assertRefused("needs a boolean result, not java.lang.Object", POLL.whenResultTested("tested"));
        assertRefused("does not go with a synchronized or a loop variant",
                OFFER.whenSynchronized("offerUnder").namingItsPlace());
        assertRefused("does not go with a synchronized or a loop variant",
                OFFER.whenInsideLoop("backEdge").namingItsPlace());
    }

    private static void assertSkew(String naming, Entry entry) {
        String message = assertRefused(naming, entry);
        assertTrue(message.contains("agent and library versions disagree"), message);
    }

    private static String assertRefused(String saying, Entry entry) {
        Executable building = () -> tableOf(entry);
        String message = assertThrows(IllegalStateException.class, building).getMessage();
        assertTrue(message.contains(saying), message);
        return message;
    }

    /** The table as the weaver builds it from its own rows, for rows of this test's. */
    private static List<?> tableOf(Entry... entries) throws Exception {
        Method targets = CollectionAccessWeaver.class.getDeclaredMethod("targets", List.class, Class.class);
        targets.setAccessible(true);
        try {
            return (List<?>) targets.invoke(null, List.of(entries), Hooks.class);
        } catch (InvocationTargetException refused) {
            throw (IllegalStateException) refused.getCause();
        }
    }
}
