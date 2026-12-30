package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.SharedMatcherDetector;
import se.deversity.asynctest.diagnostics.TimerDetector;

import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link AsyncTestContext#detector}, the one lookup in place of an accessor for each detector (#2335). */
class AsyncTestContextDetectorLookupTest {

    private static AsyncTestContext run(AsyncTestConfig.Builder config) {
        AsyncTestContext context = new AsyncTestContext(config.build());
        AsyncTestContext.install(context);
        return context;
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    @Test
    void everyDetectorIsFoundByItsClass() throws ClassNotFoundException {
        run(AsyncTestConfig.builder().detectAll(true));

        Set<DetectorType> found = EnumSet.noneOf(DetectorType.class);
        for (DetectorTrust.Row row : DetectorTrust.rows()) {
            Class<?> type = Class.forName("se.deversity.asynctest.diagnostics." + row.detectorClass());
            assertSame(type, AsyncTestContext.detector(type).getClass());
            found.add(row.type());
        }

        assertEquals(EnumSet.allOf(DetectorType.class), found);
    }

    @Test
    void itIsTheOneTheAccessorGives() {
        run(AsyncTestConfig.builder().includes(new DetectorType[] {DetectorType.TIMER}));

        TimerDetector timers = AsyncTestContext.detector(TimerDetector.class);

        assertSame(AsyncTestContext.timerDetector(), timers);
    }

    @Test
    void oneThatDoesNotRunSaysWhatToAdd() {
        run(AsyncTestConfig.builder().includes(new DetectorType[] {DetectorType.TIMER}));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> AsyncTestContext.detector(SharedMatcherDetector.class));

        assertTrue(refused.getMessage().contains("DetectorType.SHARED_MATCHER"), refused::getMessage);
    }

    @Test
    void aClassThatIsNoDetectorIsNamed() {
        run(AsyncTestConfig.builder().detectAll(true));

        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> AsyncTestContext.detector(String.class));

        assertTrue(refused.getMessage().contains("java.lang.String"), refused::getMessage);
    }

    /** Another class of the same simple name. */
    static final class TimerDetectorOfSomebodyElse {
        static final class TimerDetector { }
    }

    @Test
    void norIsOneThatOnlySharesItsName() {
        run(AsyncTestConfig.builder().detectAll(true));

        assertThrows(IllegalArgumentException.class,
                () -> AsyncTestContext.detector(TimerDetectorOfSomebodyElse.TimerDetector.class));
    }

    @Test
    void outsideARunThereIsNone() {
        assertThrows(IllegalStateException.class, () -> AsyncTestContext.detector(TimerDetector.class));
    }

    @Test
    void whatWasNamedAndNeverAskedForIsKnown() {
        AsyncTestContext context = run(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.TIMER, DetectorType.PHASER, DetectorType.DEADLOCKS})
                .excludes(new DetectorType[] {DetectorType.PHASER}));
        assertEquals(EnumSet.of(DetectorType.TIMER, DetectorType.DEADLOCKS), context.namedAndNeverAskedFor());

        assertNotNull(AsyncTestContext.timerDetector());

        assertEquals(EnumSet.of(DetectorType.DEADLOCKS), context.namedAndNeverAskedFor());
    }

    @Test
    void aSelectionNobodySpelledOutNamesNone() {
        assertEquals(Set.of(), new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build())
                .namedAndNeverAskedFor());
        assertEquals(Set.of(), new AsyncTestContext(AsyncTestConfig.builder().preset(Preset.ESSENTIALS).build())
                .namedAndNeverAskedFor());
    }
}
