package se.deversity.asynctest.agent;

import com.example.agentfixture.AtomicArrayScanner;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Reading every element of a large atomic array under {@code fields=true} takes time in proportion
 * to its size (#1848).
 *
 * <p>Each element's clock used to be found by walking a list of every element used before it, so a
 * scan of N elements took time in N squared: 80,000 elements took 77 s, on every scan, inside or
 * outside an {@code @AsyncTest}. A suite that built a Hollow index in {@code @BeforeAll} never
 * finished. These scans run outside any run, as that one did.
 */
@Tag("e2e")
class AtomicArrayScanWeavingTest {

    private static final int ELEMENTS = 80_000;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @Test
    void aLargeReferenceArrayIsScannedQuickly() {
        AtomicReferenceArray<Object> array = new AtomicReferenceArray<>(ELEMENTS);
        array.set(7, "seven");
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(1, AtomicArrayScanner.countSet(array), "the first scan");
            assertEquals(1, AtomicArrayScanner.countSet(array), "a second scan of the same array");
        }, "two scans of 80,000 elements took 155 s before #1848");
    }

    @Test
    void aLargeIntegerArrayIsScannedQuickly() {
        AtomicIntegerArray array = new AtomicIntegerArray(ELEMENTS);
        array.set(7, 3);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(3, AtomicArrayScanner.sum(array), "the first scan");
            assertEquals(3, AtomicArrayScanner.sum(array), "a second scan of the same array");
        }, "the int and long arrays were just as slow before #1848");
    }
}
