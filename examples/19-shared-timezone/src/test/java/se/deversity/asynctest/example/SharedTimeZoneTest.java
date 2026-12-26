package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.time.ZoneId;
import java.util.TimeZone;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the SharedTimeZoneDetector (Phase 12).
 *
 * THE BUG: A scheduling service adjusts a shared TimeZone's raw offset
 * to simulate different regions during tests. TimeZone is mutable and
 * setRawOffset is not thread-safe — concurrent adjustments produce
 * non-deterministic offsets, causing wrong date/time arithmetic silently.
 *
 * WHY @Test PASSES: Sequential execution means each adjustment is visible
 * before the next one; the single-thread arithmetic is always correct.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector tracks mutations
 * and reports when multiple threads mutate the same TimeZone instance.
 */
class SharedTimeZoneTest {

    static class SchedulingService {
        private final TimeZone sharedTz = TimeZone.getTimeZone("UTC");

        // Buggy: mutates shared TimeZone
        int getOffsetHours(int offsetMillis) {
            sharedTz.setRawOffset(offsetMillis); // BUG: mutates shared instance
            return sharedTz.getRawOffset() / 3_600_000;
        }

        // Fixed: create a new TimeZone per operation, or use immutable ZoneId
        int getOffsetHoursFixed(int offsetMillis) {
            TimeZone tz = TimeZone.getTimeZone("UTC");
            tz.setRawOffset(offsetMillis); // own copy — safe
            return tz.getRawOffset() / 3_600_000;
        }
    }

    /** The service the workers of the @AsyncTest methods share. */
    private final SchedulingService sharedService = new SchedulingService();

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_getOffset_singleThread() {
        SchedulingService svc = new SchedulingService();
        assertEquals(5, svc.getOffsetHours(5 * 3_600_000));
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Four workers set the offset of the service's one TimeZone in the same round.
     */
    @Disabled("Remove @Disabled to see the bug reported by SharedTimeZoneDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.SHARED_TIMEZONE)
    void part2_detectsSharedTimeZone() {
        AsyncTestContext.sharedTimeZoneDetector()
                .recordMutation(sharedService.sharedTz, "setRawOffset", Thread.currentThread());
        sharedService.getOffsetHours(5 * 3_600_000);
    }

    // =========================================================================
    // Part 3: Fixed — use immutable ZoneId (java.time)
    // =========================================================================

    @Test
    void part3_fixed_immutableZoneId() {
        // ZoneId is immutable and thread-safe
        ZoneId utcPlus5 = ZoneId.of("UTC+5");
        assertNotNull(utcPlus5);
        assertEquals("UTC+05:00", utcPlus5.toString());
    }

    /** Each worker asks for its own offset and has to get that one back; the shared zone mixes them up. */
    @AsyncTest(threads = 4, invocations = 50, failOn = FailOn.LOW, includes = DetectorType.SHARED_TIMEZONE)
    void part3_fixed_copyPerCall_concurrent() {
        int hours = (int) (Thread.currentThread().threadId() % 12);
        for (int i = 0; i < 1_000; i++) {
            assertEquals(hours, sharedService.getOffsetHoursFixed(hours * 3_600_000));
        }
    }
}
