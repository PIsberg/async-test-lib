package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.TrustTier;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The bundle for a build gate, the ones for a domain, and how bundles are put together (#2335). */
class PresetBundlesTest {

    private static Set<DetectorType> selectionOf(String method) throws NoSuchMethodException {
        return AsyncTestConfig.from(Fixtures.class.getDeclaredMethod(method).getAnnotation(AsyncTest.class))
                .enabledDetectors();
    }

    private static Set<DetectorType> union(Preset... presets) {
        Set<DetectorType> all = EnumSet.noneOf(DetectorType.class);
        for (Preset preset : presets) {
            all.addAll(preset.enabled());
        }
        return all;
    }

    /** {@return the detectors whose constant matches {@code name}} */
    private static Set<DetectorType> named(String name) {
        Pattern pattern = Pattern.compile(name);
        return Arrays.stream(DetectorType.values()).filter(type -> pattern.matcher(type.name()).find())
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DetectorType.class)));
    }

    @Test
    void theGateHoldsEveryVerdictAndNothingWeaker() {
        Set<DetectorType> verdicts = Arrays.stream(DetectorType.values())
                .filter(type -> DetectorTrust.tierOf(type) == TrustTier.VERDICT)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DetectorType.class)));

        assertEquals(verdicts, Preset.CI_GATE.enabled());
        assertFalse(verdicts.contains(DetectorType.RACE_CONDITIONS), "a prompt to look, which no build should fail on");
    }

    /** So a detector added later cannot be left out of the bundle its name belongs in. */
    @Test
    void aDetectorNamedForADomainIsInItsBundle() {
        assertHolds(Preset.VIRTUAL_THREADS, "^VIRTUAL_THREAD|^SCOPE|^STRUCTURED_|^PLATFORM_THREAD");
        assertHolds(Preset.IO_AND_RESOURCES, "^NIO_|^FILE_|^MAPPED_|^PROCESS_|^POOLED_|^JDBC_|^HTTP_|_IO_|CLEANER|RESOURCE_LEAKS|SHUTDOWN_HOOK");
        assertHolds(Preset.CRYPTO_AND_SECURITY, "CRYPTO|DIGEST|SECURE|KDF|_SSL_");
        assertHolds(Preset.KOTLIN, "KOTLIN|COROUTINE");
    }

    private static void assertHolds(Preset preset, String names) {
        Set<DetectorType> missing = named(names);
        assertTrue(missing.size() > 2, names + " matches " + missing);
        missing.removeAll(preset.enabled());
        assertTrue(missing.isEmpty(), preset + " lacks " + missing);
    }

    @Test
    void presetsAddUp() throws Exception {
        assertEquals(union(Preset.ESSENTIALS, Preset.VIRTUAL_THREADS), selectionOf("two"));
        assertEquals(Preset.KOTLIN.enabled(), selectionOf("one"), "the list replaces the default");
        assertEquals(EnumSet.noneOf(DetectorType.class), selectionOf("none"));
        assertEquals(EnumSet.allOf(DetectorType.class), selectionOf("oneOfThemAll"));
    }

    @Test
    void theOtherAttributesKeepTheirRank() throws Exception {
        assertEquals(EnumSet.of(DetectorType.TIMER), selectionOf("included"));
        assertEquals(EnumSet.allOf(DetectorType.class), selectionOf("everything"));
        Set<DetectorType> less = union(Preset.ESSENTIALS, Preset.KOTLIN);
        less.remove(DetectorType.DEADLOCKS);
        assertEquals(less, selectionOf("excluded"));
    }

    @Test
    void theBuilderAddsThemUpAsTheAnnotationDoes() {
        assertEquals(union(Preset.CI_FAST, Preset.KOTLIN),
                AsyncTestConfig.builder().presets(Preset.CI_FAST, Preset.KOTLIN).build().enabledDetectors());
        assertEquals(EnumSet.allOf(DetectorType.class),
                AsyncTestConfig.builder().presets(Preset.KOTLIN, Preset.STRICT).build().enabledDetectors());
        assertEquals(Preset.CI_FAST.enabled(),
                AsyncTestConfig.builder().presets(Preset.KOTLIN).preset(Preset.CI_FAST).build().enabledDetectors(),
                "the last call decides");
        assertThrows(IllegalArgumentException.class, () -> AsyncTestConfig.builder().presets());
        assertThrows(NullPointerException.class, () -> AsyncTestConfig.builder().presets(Preset.KOTLIN, null));
    }

    static class Fixtures {
        @AsyncTest(presets = {Preset.ESSENTIALS, Preset.VIRTUAL_THREADS})
        void two() { }

        @AsyncTest(presets = Preset.KOTLIN)
        void one() { }

        @AsyncTest(presets = Preset.NONE)
        void none() { }

        @AsyncTest(presets = {Preset.KOTLIN, Preset.ALL})
        void oneOfThemAll() { }

        @AsyncTest(presets = Preset.KOTLIN, includes = DetectorType.TIMER)
        void included() { }

        @AsyncTest(presets = Preset.KOTLIN, detectAll = true)
        void everything() { }

        @AsyncTest(presets = {Preset.ESSENTIALS, Preset.KOTLIN}, excludes = DetectorType.DEADLOCKS)
        void excluded() { }
    }
}
