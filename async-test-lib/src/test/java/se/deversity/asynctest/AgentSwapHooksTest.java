package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The woven atomics feed {@code ATOMIC_REFERENCE_VALUE_IDENTITY_CAS} (#2332): each swap, and each store. */
@SuppressWarnings("removal") // boxes that are no cached ones
class AgentSwapHooksTest {

    /** The number that is in every slot. */
    private final Object first = new Integer(1000);
    private final AtomicReference<Object> atomic = new AtomicReference<>(first);
    private final AtomicReferenceArray<Object> array = new AtomicReferenceArray<>(new Object[] {first});
    private final AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(first, 1);
    private final AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(first, true);

    /** Each woven swap: it expects the first argument, offers the second, and says whether it swapped. */
    private final Map<String, BiFunction<Object, Object, Boolean>> swaps = new TreeMap<>(Map.ofEntries(
            Map.entry("AtomicReference compareAndSet", (e, u) -> TelemetryRegistry.compareAndSetAtomicReference(atomic, e, u)),
            Map.entry("AtomicReference weakVolatile", (e, u) -> TelemetryRegistry.weakCompareAndSetVolatileAtomicReference(atomic, e, u)),
            Map.entry("AtomicReference weakAcquire", (e, u) -> TelemetryRegistry.weakCompareAndSetAcquireAtomicReference(atomic, e, u)),
            Map.entry("AtomicReference weakRelease", (e, u) -> TelemetryRegistry.weakCompareAndSetReleaseAtomicReference(atomic, e, u)),
            Map.entry("AtomicReference exchange", (e, u) -> TelemetryRegistry.compareAndExchangeAtomicReference(atomic, e, u) == e),
            Map.entry("AtomicReference exchangeAcquire", (e, u) -> TelemetryRegistry.compareAndExchangeAcquireAtomicReference(atomic, e, u) == e),
            Map.entry("AtomicReference exchangeRelease", (e, u) -> TelemetryRegistry.compareAndExchangeReleaseAtomicReference(atomic, e, u) == e),
            Map.entry("AtomicReferenceArray compareAndSet", (e, u) -> TelemetryRegistry.compareAndSetReferenceArray(array, 0, e, u)),
            Map.entry("AtomicReferenceArray weakVolatile", (e, u) -> TelemetryRegistry.weakCompareAndSetVolatileReferenceArray(array, 0, e, u)),
            Map.entry("AtomicReferenceArray weakAcquire", (e, u) -> TelemetryRegistry.weakCompareAndSetAcquireReferenceArray(array, 0, e, u)),
            Map.entry("AtomicReferenceArray weakRelease", (e, u) -> TelemetryRegistry.weakCompareAndSetReleaseReferenceArray(array, 0, e, u)),
            Map.entry("AtomicReferenceArray exchange", (e, u) -> TelemetryRegistry.compareAndExchangeReferenceArray(array, 0, e, u) == e),
            Map.entry("AtomicStampedReference compareAndSet", (e, u) -> TelemetryRegistry.compareAndSetStampedReference(stamped, e, u, 1, 1)),
            Map.entry("AtomicStampedReference weak", (e, u) -> TelemetryRegistry.weakCompareAndSetStampedReference(stamped, e, u, 1, 1)),
            Map.entry("AtomicMarkableReference compareAndSet", (e, u) -> TelemetryRegistry.compareAndSetMarkableReference(marked, e, u, true, true)),
            Map.entry("AtomicMarkableReference weak", (e, u) -> TelemetryRegistry.weakCompareAndSetMarkableReference(marked, e, u, true, true))));

    /** Each woven store that compares nothing. */
    private final Map<String, BiConsumer<AgentSwapHooksTest, Object>> stores = new TreeMap<>(Map.of(
            "AtomicReference set", (t, v) -> TelemetryRegistry.setAtomicReference(t.atomic, v),
            "AtomicReference lazySet", (t, v) -> TelemetryRegistry.lazySetAtomicReference(t.atomic, v),
            "AtomicReference setRelease", (t, v) -> TelemetryRegistry.setReleaseAtomicReference(t.atomic, v),
            "AtomicReference getAndSet", (t, v) -> TelemetryRegistry.getAndSetAtomicReference(t.atomic, v),
            "AtomicReferenceArray set", (t, v) -> TelemetryRegistry.setReferenceArray(t.array, 0, v),
            "AtomicReferenceArray lazySet", (t, v) -> TelemetryRegistry.lazySetReferenceArray(t.array, 0, v),
            "AtomicReferenceArray setRelease", (t, v) -> TelemetryRegistry.setReleaseReferenceArray(t.array, 0, v),
            "AtomicReferenceArray getAndSet", (t, v) -> TelemetryRegistry.getAndSetReferenceArray(t.array, 0, v),
            "AtomicStampedReference set", (t, v) -> TelemetryRegistry.setStampedReference(t.stamped, v, 1),
            "AtomicMarkableReference set", (t, v) -> TelemetryRegistry.setMarkableReference(t.marked, v, true)));

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS}).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static List<Violation> findings() {
        return AsyncTestContext.atomicReferenceValueIdentityCasDetector().analyze().structuredViolations;
    }

    @Test
    void eachSwapThatExpectsAnEqualNumberIsReported() {
        swaps.forEach((name, swap) -> {
            install(); // a detector for each, or one finding would hide that another is missing
            assertFalse(swap.apply(new Integer(1000), new Integer(1001)), name);

            assertEquals(1, findings().size(), name);
            assertEquals(name.substring(0, name.indexOf(' ')), findings().get(0).attributes().get("reference"), name);
        });
    }

    @Test
    void noSwapThatExpectsTheObjectItReadIs() {
        swaps.forEach((name, swap) -> {
            Object same = new Integer(1000);
            stores.values().forEach(store -> store.accept(this, same));
            assertTrue(swap.apply(same, new Integer(1000)), name);
            assertFalse(swap.apply(same, new Integer(1001)), name + " and it was replaced by an equal one since");
        });

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void theFirstOneIsKnownOnceAStoreReplacedIt() {
        stores.forEach((name, store) -> {
            install();
            AgentSwapHooksTest fresh = new AgentSwapHooksTest();
            store.accept(fresh, new Integer(1000));
            swaps.keySet().stream().filter(swap -> swap.startsWith(name.substring(0, name.indexOf(' ') + 1)))
                    .forEach(swap -> assertFalse(fresh.swaps.get(swap).apply(fresh.first, new Integer(1001)), name + ", " + swap));

            assertTrue(findings().isEmpty(), () -> name + ": it was read there before: " + findings());
        });
    }

    @Test
    void soIsWhatASwapReplacedAndWhatItStored() {
        swaps.keySet().forEach(name -> {
            install();
            AgentSwapHooksTest fresh = new AgentSwapHooksTest();
            BiFunction<Object, Object, Boolean> swap = fresh.swaps.get(name);
            Object mine = new Integer(1000);
            assertTrue(swap.apply(fresh.first, mine), name);
            assertTrue(swap.apply(mine, new Integer(1000)), name);
            assertFalse(swap.apply(fresh.first, new Integer(1001)), name);
            assertFalse(swap.apply(mine, new Integer(1001)), name);

            assertTrue(findings().isEmpty(), () -> name + ": both were there: " + findings());
        });
    }

    @Test
    void aWrongStampIsTheReasonOfItsOwn() {
        assertFalse(TelemetryRegistry.compareAndSetStampedReference(stamped, new Integer(1000), 1, 2, 3));
        assertFalse(TelemetryRegistry.compareAndSetMarkableReference(marked, new Integer(1000), 1, false, true));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void anIndexOutOfRangeIsStillTheProgramsMistake() {
        String own = "";
        try {
            array.set(1, first);
        } catch (IndexOutOfBoundsException e) {
            own = String.valueOf(e.getMessage());
        }
        try {
            TelemetryRegistry.setReferenceArray(array, 1, first);
        } catch (IndexOutOfBoundsException e) {
            assertEquals(own, e.getMessage());
            return;
        }
        throw new AssertionError("no exception");
    }
}
