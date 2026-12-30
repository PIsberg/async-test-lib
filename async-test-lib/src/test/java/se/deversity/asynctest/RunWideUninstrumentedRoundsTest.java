package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code -Dasync-test.uninstrumentedRounds=N} gives every {@code @AsyncTest} that names no number N of them (#2334). */
class RunWideUninstrumentedRoundsTest {

    private static final String PROPERTY = "async-test.uninstrumentedRounds";

    @AfterEach
    void clearProperty() {
        System.clearProperty(PROPERTY);
    }

    private static int roundsOf(String method) throws NoSuchMethodException {
        return AsyncTestConfig.from(Fixtures.class.getDeclaredMethod(method).getAnnotation(AsyncTest.class))
                .uninstrumentedRounds;
    }

    @Test
    void unsetTheAnnotationDecides() throws Exception {
        assertEquals(0, roundsOf("bare"));
        assertEquals(7, roundsOf("seven"));
    }

    @Test
    void setItAppliesWhereTheAnnotationNamesNoNumber() throws Exception {
        System.setProperty(PROPERTY, "20");
        assertEquals(20, roundsOf("bare"));
        assertEquals(7, roundsOf("seven"));
    }

    @Test
    void whatIsNoNumberFailsTheTestsInsteadOfAddingNone() {
        System.setProperty(PROPERTY, "many");
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> roundsOf("bare"));
        assertTrue(refused.getMessage().contains(PROPERTY) && refused.getMessage().contains("many"), refused.getMessage());
    }

    /** Annotated methods read by reflection; never run by JUnit from here. */
    static final class Fixtures {
        @AsyncTest
        void bare() {
        }

        @AsyncTest(uninstrumentedRounds = 7)
        void seven() {
        }
    }
}
