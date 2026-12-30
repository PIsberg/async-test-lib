package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the accessor-to-field mapping that lets a getter and its setter correlate.
 *
 * <p>The advice identifies an access by {@code declaringType.methodName}, so
 * {@code Account.getBalance} and {@code Account.setBalance} arrive as two identifiers.
 * {@link AtomicityValidator} keys its history by identifier and reports a field that more than
 * one thread both read and wrote — which a getter identifier (reads only) and a setter identifier
 * (writes only) can never satisfy separately. The mapping is what makes that finding reachable
 * from agent data at all, so it is worth pinning rather than leaving to the one end-to-end test.
 */
class TelemetryBridgeFieldIdentifierTest {

    /** Activating a bridge starts the registry, and closing the bridge leaves it running, as the agent needs. */
    @AfterEach
    void stopTheRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("a getter and its setter map to the same field identifier")
    void accessorsForOneFieldShareAnIdentifier() {
        assertEquals("com.example.Account.balance",
                TelemetryBridge.fieldIdentifier("com.example.Account.getBalance"));
        assertEquals("com.example.Account.balance",
                TelemetryBridge.fieldIdentifier("com.example.Account.setBalance"));
        assertEquals("com.example.Account.open",
                TelemetryBridge.fieldIdentifier("com.example.Account.isOpen"));
    }

    @Test
    @DisplayName("identifiers that only look like accessors are left alone")
    void nonAccessorsAreUnchanged() {
        // Byte Buddy's JavaBean matchers can select these too: no-argument, non-void "getter",
        // and "isolate". Folding them would invent a field called "ter" or "olate".
        assertEquals("com.example.Parser.getter",
                TelemetryBridge.fieldIdentifier("com.example.Parser.getter"));
        assertEquals("com.example.Parser.isolate",
                TelemetryBridge.fieldIdentifier("com.example.Parser.isolate"));
        // Bare prefixes have no property after them.
        assertEquals("com.example.Parser.get", TelemetryBridge.fieldIdentifier("com.example.Parser.get"));
        // Identifiers from manual TelemetryRegistry.recordAccess callers are not accessors.
        assertEquals("SharedCounter.value", TelemetryBridge.fieldIdentifier("SharedCounter.value"));
        assertEquals("noDotHere", TelemetryBridge.fieldIdentifier("noDotHere"));
    }

    @Test
    @DisplayName("a field one thread reads and another writes is reported, via its accessors")
    void crossThreadReadWriteThroughAccessorsIsReported() {
        AtomicityValidator validator = new AtomicityValidator();

        // What the agent produces: thread 1 calls the getter, thread 2 calls the setter.
        validator.recordFieldAccess(
                TelemetryBridge.fieldIdentifier("com.example.Account.getBalance"), null, false, 1L);
        validator.recordFieldAccess(
                TelemetryBridge.fieldIdentifier("com.example.Account.setBalance"), null, true, 2L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertTrue(report.unsafeFieldAccesses.stream()
                        .anyMatch(f -> f.startsWith("com.example.Account.balance")),
                "A field read on one thread and written on another is the mixed read/write "
                        + "finding this analysis exists for; without the accessor mapping the two "
                        + "accesses land under different identifiers and it never fires. Got: "
                        + report.unsafeFieldAccesses);
    }

    @Test
    @DisplayName("without the mapping the same accesses produce no mixed read/write finding")
    void rawAccessorIdentifiersProduceNoFinding() {
        AtomicityValidator validator = new AtomicityValidator();

        validator.recordFieldAccess("com.example.Account.getBalance", null, false, 1L);
        validator.recordFieldAccess("com.example.Account.setBalance", null, true, 2L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertFalse(report.unsafeFieldAccesses.stream()
                        .anyMatch(f -> f.contains("Balance")),
                "This is the behaviour the mapping exists to change: keyed by accessor name, the "
                        + "getter bucket holds only reads and the setter bucket only writes, so "
                        + "the mixed read/write condition cannot be met. If this ever starts "
                        + "finding something, AtomicityValidator's keying changed and the mapping "
                        + "should be revisited.");
    }

    @Test
    @DisplayName("the bridge maps an accessor pair it has seen before, and one that arrives after the memo is full")
    void bridgeNormalisesOnTheMemoHitPathAndPastTheCap() {
        AtomicityValidator validator = new AtomicityValidator();
        try (TelemetryBridge bridge = TelemetryBridge.activate(validator, Set.of(1L, 2L))) {
            // Seen repeatedly: every event after the first takes the remembered answer (#704).
            for (int n = 0; n < 3; n++) {
                bridge.onEvent(1L, "com.example.Account.getBalance", false);
                bridge.onEvent(2L, "com.example.Account.setBalance", true);
            }
            // Fill the memo, as a manual recordAccess caller with generated names could.
            for (int n = 0; n <= TelemetryBridge.MAX_MEMOIZED_IDENTIFIERS; n++) {
                bridge.onEvent(1L, "com.example.Generated.name" + n, false);
            }
            // Arrives with no room left: it must be computed, not skipped and not passed raw.
            bridge.onEvent(1L, "com.example.Late.getTotal", false);
            bridge.onEvent(2L, "com.example.Late.setTotal", true);
        }

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertTrue(report.unsafeFieldAccesses.stream()
                        .anyMatch(f -> f.startsWith("com.example.Account.balance")),
                "memo-hit path lost the mapping. Got: " + report.unsafeFieldAccesses);
        assertTrue(report.unsafeFieldAccesses.stream()
                        .anyMatch(f -> f.startsWith("com.example.Late.total")),
                "a name arriving after the memo is full must still be normalised, or the getter "
                        + "and setter land in separate buckets and the finding never fires. Got: "
                        + report.unsafeFieldAccesses);
    }

    /** Declares a field whose own name reads like an accessor, as TinkerGraph's element does. */
    static final class Element {
        boolean isDeleted;
    }

    /** Declares the property its accessors name, and no field called getBalance or setBalance. */
    static final class Account {
        long balance;
    }

    private static void access(TelemetryBridge bridge, long thread, String name, boolean write, Object receiver) {
        bridge.onEvent(thread, name, write, 0L, false, Integer.MIN_VALUE, System.identityHashCode(receiver),
                false, 0, 0, 0, receiver, null, 0L);
    }

    @Test
    @DisplayName("a field named like an accessor keeps its own name (#1858)")
    void aFieldNamedLikeAnAccessorIsNotFolded() {
        AtomicityValidator validator = new AtomicityValidator();
        Element element = new Element();
        Account account = new Account();
        String elementType = Element.class.getName();
        String accountType = Account.class.getName();
        try (TelemetryBridge bridge = TelemetryBridge.activate(validator, Set.of(1L, 2L))) {
            for (int n = 0; n < 3; n++) {
                // A field instruction on isDeleted, read on one thread and written on another.
                access(bridge, 1L, elementType + ".isDeleted", false, element);
                access(bridge, 2L, elementType + ".isDeleted", true, element);
                // Accessor advice on Account: still folded into the field it names.
                access(bridge, 1L, accountType + ".getBalance", false, account);
                access(bridge, 2L, accountType + ".setBalance", true, account);
            }
        }

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertTrue(report.unsafeFieldAccesses.stream().anyMatch(f -> f.startsWith(elementType + ".isDeleted")),
                "the finding must name the field that exists. Got: " + report.unsafeFieldAccesses);
        assertFalse(report.unsafeFieldAccesses.stream().anyMatch(f -> f.startsWith(elementType + ".deleted")),
                "Element has no field called deleted. Got: " + report.unsafeFieldAccesses);
        assertTrue(report.unsafeFieldAccesses.stream().anyMatch(f -> f.startsWith(accountType + ".balance")),
                "accessors of a field named otherwise must still fold. Got: " + report.unsafeFieldAccesses);
    }
}
