package se.deversity.asynctest.agent;

import java.util.Map;

/**
 * The calls of the {@code java.util.concurrent.atomic} classes {@link FieldAccessWeaver} substitutes, by name, each
 * with the exact descriptor it is matched on. The hook of a call is its name plus the suffix its table names.
 */
final class AtomicForms {

    private AtomicForms() {
    }

    /** Descriptors of the int functional forms, which the update and accumulate calls take. */
    private static final String UNARY = "Ljava/util/function/IntUnaryOperator;";
    private static final String BINARY = "Ljava/util/function/IntBinaryOperator;";

    /** The erased {@code Object} descriptor element the reference-slot tables are written in. */
    private static final String OBJECT = "Ljava/lang/Object;";

    /**
     * The {@code AtomicIntegerFieldUpdater} calls substituted, by name, with the exact descriptor
     * each is matched on; the hook is the name plus {@code IntUpdater} (#558, #658, #667).
     */
    static final Map<String, String> INT_UPDATER_FORMS = Map.ofEntries(
            // The read and the increments, the halves of a check-then-act on the field (#1275).
            Map.entry("get", "(Ljava/lang/Object;)I"),
            Map.entry("incrementAndGet", "(Ljava/lang/Object;)I"),
            Map.entry("getAndIncrement", "(Ljava/lang/Object;)I"),
            Map.entry("compareAndSet", "(Ljava/lang/Object;II)Z"),
            Map.entry("weakCompareAndSet", "(Ljava/lang/Object;II)Z"),
            Map.entry("set", "(Ljava/lang/Object;I)V"),
            Map.entry("lazySet", "(Ljava/lang/Object;I)V"),
            Map.entry("getAndSet", "(Ljava/lang/Object;I)I"),
            Map.entry("getAndAdd", "(Ljava/lang/Object;I)I"),
            Map.entry("addAndGet", "(Ljava/lang/Object;I)I"),
            Map.entry("getAndDecrement", "(Ljava/lang/Object;)I"),
            Map.entry("decrementAndGet", "(Ljava/lang/Object;)I"),
            Map.entry("getAndUpdate", "(Ljava/lang/Object;" + UNARY + ")I"),
            Map.entry("updateAndGet", "(Ljava/lang/Object;" + UNARY + ")I"),
            Map.entry("getAndAccumulate", "(Ljava/lang/Object;I" + BINARY + ")I"),
            Map.entry("accumulateAndGet", "(Ljava/lang/Object;I" + BINARY + ")I"));

    /**
     * The {@code AtomicLongFieldUpdater} calls substituted; the hook is the name plus
     * {@code LongUpdater} (#1275, #1317). Every form that orders or checks something, and
     * {@code weakCompareAndSet}, whose plain semantics its hook keeps (it releases nothing), so a drain
     * taking through it reaches the drain gate (#2105).
     */
    static final Map<String, String> LONG_UPDATER_FORMS = Map.ofEntries(
            Map.entry("get", "(Ljava/lang/Object;)J"),
            Map.entry("set", "(Ljava/lang/Object;J)V"),
            Map.entry("lazySet", "(Ljava/lang/Object;J)V"),
            Map.entry("compareAndSet", "(Ljava/lang/Object;JJ)Z"),
            Map.entry("weakCompareAndSet", "(Ljava/lang/Object;JJ)Z"),
            Map.entry("getAndSet", "(Ljava/lang/Object;J)J"),
            Map.entry("getAndAdd", "(Ljava/lang/Object;J)J"),
            Map.entry("addAndGet", "(Ljava/lang/Object;J)J"),
            Map.entry("getAndIncrement", "(Ljava/lang/Object;)J"),
            Map.entry("incrementAndGet", "(Ljava/lang/Object;)J"),
            Map.entry("getAndDecrement", "(Ljava/lang/Object;)J"),
            Map.entry("decrementAndGet", "(Ljava/lang/Object;)J"),
            Map.entry("getAndUpdate", "(Ljava/lang/Object;Ljava/util/function/LongUnaryOperator;)J"),
            Map.entry("updateAndGet", "(Ljava/lang/Object;Ljava/util/function/LongUnaryOperator;)J"),
            Map.entry("getAndAccumulate", "(Ljava/lang/Object;JLjava/util/function/LongBinaryOperator;)J"),
            Map.entry("accumulateAndGet", "(Ljava/lang/Object;JLjava/util/function/LongBinaryOperator;)J"));

    /**
     * The {@code AtomicIntegerArray} calls substituted; the hook is the name plus
     * {@code AtomicIntegerArray} (#1317). Every form that orders something: the plain, opaque and
     * acquire-only stores and the deprecated {@code weakCompareAndSet} are left alone.
     */
    static final Map<String, String> ATOMIC_INTEGER_ARRAY_FORMS = Map.ofEntries(
            Map.entry("get", "(I)I"),
            Map.entry("getAcquire", "(I)I"),
            Map.entry("set", "(II)V"),
            Map.entry("lazySet", "(II)V"),
            Map.entry("setRelease", "(II)V"),
            Map.entry("compareAndSet", "(III)Z"),
            Map.entry("weakCompareAndSetVolatile", "(III)Z"),
            Map.entry("weakCompareAndSetRelease", "(III)Z"),
            Map.entry("compareAndExchange", "(III)I"),
            Map.entry("compareAndExchangeAcquire", "(III)I"),
            Map.entry("compareAndExchangeRelease", "(III)I"),
            Map.entry("getAndSet", "(II)I"),
            Map.entry("getAndAdd", "(II)I"),
            Map.entry("addAndGet", "(II)I"),
            Map.entry("getAndIncrement", "(I)I"),
            Map.entry("incrementAndGet", "(I)I"),
            Map.entry("getAndDecrement", "(I)I"),
            Map.entry("decrementAndGet", "(I)I"),
            Map.entry("getAndUpdate", "(ILjava/util/function/IntUnaryOperator;)I"),
            Map.entry("updateAndGet", "(ILjava/util/function/IntUnaryOperator;)I"),
            Map.entry("getAndAccumulate", "(IILjava/util/function/IntBinaryOperator;)I"),
            Map.entry("accumulateAndGet", "(IILjava/util/function/IntBinaryOperator;)I"));

    /** {@link #ATOMIC_INTEGER_ARRAY_FORMS} for an {@code AtomicLongArray}; the hook suffix is {@code AtomicLongArray}. */
    static final Map<String, String> ATOMIC_LONG_ARRAY_FORMS = Map.ofEntries(
            Map.entry("get", "(I)J"),
            Map.entry("getAcquire", "(I)J"),
            Map.entry("set", "(IJ)V"),
            Map.entry("lazySet", "(IJ)V"),
            Map.entry("setRelease", "(IJ)V"),
            Map.entry("compareAndSet", "(IJJ)Z"),
            Map.entry("weakCompareAndSetVolatile", "(IJJ)Z"),
            Map.entry("weakCompareAndSetRelease", "(IJJ)Z"),
            Map.entry("compareAndExchange", "(IJJ)J"),
            Map.entry("compareAndExchangeAcquire", "(IJJ)J"),
            Map.entry("compareAndExchangeRelease", "(IJJ)J"),
            Map.entry("getAndSet", "(IJ)J"),
            Map.entry("getAndAdd", "(IJ)J"),
            Map.entry("addAndGet", "(IJ)J"),
            Map.entry("getAndIncrement", "(I)J"),
            Map.entry("incrementAndGet", "(I)J"),
            Map.entry("getAndDecrement", "(I)J"),
            Map.entry("decrementAndGet", "(I)J"),
            Map.entry("getAndUpdate", "(ILjava/util/function/LongUnaryOperator;)J"),
            Map.entry("updateAndGet", "(ILjava/util/function/LongUnaryOperator;)J"),
            Map.entry("getAndAccumulate", "(IJLjava/util/function/LongBinaryOperator;)J"),
            Map.entry("accumulateAndGet", "(IJLjava/util/function/LongBinaryOperator;)J"));

    /** The {@code AtomicBoolean} calls substituted; the hook is the name plus {@code AtomicBoolean}. */
    static final Map<String, String> ATOMIC_BOOLEAN_FORMS = Map.ofEntries(
            // A volatile read: the acquire of the store it returned (#1315), and getAcquire (#1317).
            Map.entry("get", "()Z"),
            Map.entry("getAcquire", "()Z"),
            Map.entry("compareAndSet", "(ZZ)Z"),
            Map.entry("getAndSet", "(Z)Z"),
            Map.entry("set", "(Z)V"),
            Map.entry("lazySet", "(Z)V"),
            Map.entry("setPlain", "(Z)V"),
            Map.entry("setOpaque", "(Z)V"),
            Map.entry("setRelease", "(Z)V"),
            Map.entry("compareAndExchange", "(ZZ)Z"),
            Map.entry("compareAndExchangeAcquire", "(ZZ)Z"),
            Map.entry("compareAndExchangeRelease", "(ZZ)Z"),
            Map.entry("weakCompareAndSet", "(ZZ)Z"),
            Map.entry("weakCompareAndSetPlain", "(ZZ)Z"),
            Map.entry("weakCompareAndSetVolatile", "(ZZ)Z"),
            Map.entry("weakCompareAndSetAcquire", "(ZZ)Z"),
            Map.entry("weakCompareAndSetRelease", "(ZZ)Z"));

    /** The {@code AtomicInteger} calls substituted; the hook is the name plus {@code AtomicInteger}. */
    static final Map<String, String> ATOMIC_INTEGER_FORMS = Map.ofEntries(
            Map.entry("get", "()I"),
            // The other acquiring reads, each the acquire of the store it returned (#1317).
            Map.entry("getAcquire", "()I"),
            Map.entry("intValue", "()I"),
            Map.entry("longValue", "()J"),
            // Never a release: the act half of a check-then-act (#1249).
            Map.entry("incrementAndGet", "()I"),
            Map.entry("getAndIncrement", "()I"),
            Map.entry("compareAndSet", "(II)Z"),
            Map.entry("set", "(I)V"),
            Map.entry("lazySet", "(I)V"),
            Map.entry("setPlain", "(I)V"),
            Map.entry("setOpaque", "(I)V"),
            Map.entry("setRelease", "(I)V"),
            Map.entry("getAndSet", "(I)I"),
            Map.entry("getAndAdd", "(I)I"),
            Map.entry("addAndGet", "(I)I"),
            Map.entry("getAndDecrement", "()I"),
            Map.entry("decrementAndGet", "()I"),
            Map.entry("compareAndExchange", "(II)I"),
            Map.entry("compareAndExchangeAcquire", "(II)I"),
            Map.entry("compareAndExchangeRelease", "(II)I"),
            Map.entry("weakCompareAndSet", "(II)Z"),
            Map.entry("weakCompareAndSetPlain", "(II)Z"),
            Map.entry("weakCompareAndSetVolatile", "(II)Z"),
            Map.entry("weakCompareAndSetAcquire", "(II)Z"),
            Map.entry("weakCompareAndSetRelease", "(II)Z"),
            Map.entry("getAndUpdate", "(" + UNARY + ")I"),
            Map.entry("updateAndGet", "(" + UNARY + ")I"),
            Map.entry("getAndAccumulate", "(I" + BINARY + ")I"),
            Map.entry("accumulateAndGet", "(I" + BINARY + ")I"));

    /**
     * The {@code AtomicLong} calls substituted for a get then set (#1157) or a get then an
     * arithmetic update (#1249), never as a lock.
     */
    static final Map<String, String> ATOMIC_LONG_FORMS = Map.ofEntries(
            Map.entry("get", "()J"),
            // The other acquiring reads, each the acquire of the store it returned (#1317).
            Map.entry("getAcquire", "()J"),
            Map.entry("longValue", "()J"),
            Map.entry("intValue", "()I"),
            Map.entry("set", "(J)V"),
            Map.entry("lazySet", "(J)V"),
            Map.entry("setRelease", "(J)V"),
            // The plain and opaque stores order nothing; woven for the drain gate only (#2105).
            Map.entry("setPlain", "(J)V"),
            Map.entry("setOpaque", "(J)V"),
            Map.entry("compareAndSet", "(JJ)Z"),
            // The deprecated plain swap, woven for the drain gate only (#2105): it orders nothing.
            Map.entry("weakCompareAndSet", "(JJ)Z"),
            Map.entry("weakCompareAndSetPlain", "(JJ)Z"),
            Map.entry("weakCompareAndSetVolatile", "(JJ)Z"),
            Map.entry("incrementAndGet", "()J"),
            Map.entry("getAndIncrement", "()J"),
            Map.entry("decrementAndGet", "()J"),
            Map.entry("getAndDecrement", "()J"),
            Map.entry("addAndGet", "(J)J"),
            Map.entry("getAndAdd", "(J)J"),
            // The rest of the swaps and updates, as AtomicInteger's (#1317).
            Map.entry("getAndSet", "(J)J"),
            Map.entry("compareAndExchange", "(JJ)J"),
            Map.entry("compareAndExchangeAcquire", "(JJ)J"),
            Map.entry("compareAndExchangeRelease", "(JJ)J"),
            Map.entry("weakCompareAndSetAcquire", "(JJ)Z"),
            Map.entry("weakCompareAndSetRelease", "(JJ)Z"),
            Map.entry("getAndUpdate", "(Ljava/util/function/LongUnaryOperator;)J"),
            Map.entry("updateAndGet", "(Ljava/util/function/LongUnaryOperator;)J"),
            Map.entry("getAndAccumulate", "(JLjava/util/function/LongBinaryOperator;)J"),
            Map.entry("accumulateAndGet", "(JLjava/util/function/LongBinaryOperator;)J"));

    /**
     * The {@code AtomicReference} calls substituted; the hook is the name plus {@code AtomicReference}.
     * The stores are offers (#664) and releases, and the two acquiring reads are acquires of the
     * store whose value they returned, the model a volatile field has (#741). The update,
     * accumulate, exchange and weak-volatile forms store with a volatile write too, and their
     * hooks run them as that read and that swap (#1334). The acquire and release flavours order
     * the side they name (#1336). {@code weakCompareAndSetPlain} and the deprecated
     * {@code weakCompareAndSet} have plain memory semantics and are left alone.
     */
    static final Map<String, String> ATOMIC_REFERENCE_FORMS = Map.ofEntries(
            Map.entry("set", "(" + OBJECT + ")V"),
            Map.entry("lazySet", "(" + OBJECT + ")V"),
            Map.entry("setRelease", "(" + OBJECT + ")V"),
            Map.entry("compareAndSet", "(" + OBJECT + OBJECT + ")Z"),
            Map.entry("getAndSet", "(" + OBJECT + ")" + OBJECT),
            Map.entry("get", "()" + OBJECT),
            Map.entry("getAcquire", "()" + OBJECT),
            Map.entry("updateAndGet", "(Ljava/util/function/UnaryOperator;)" + OBJECT),
            Map.entry("getAndUpdate", "(Ljava/util/function/UnaryOperator;)" + OBJECT),
            Map.entry("accumulateAndGet", "(" + OBJECT + "Ljava/util/function/BinaryOperator;)" + OBJECT),
            Map.entry("getAndAccumulate", "(" + OBJECT + "Ljava/util/function/BinaryOperator;)" + OBJECT),
            Map.entry("compareAndExchange", "(" + OBJECT + OBJECT + ")" + OBJECT),
            Map.entry("weakCompareAndSetVolatile", "(" + OBJECT + OBJECT + ")Z"),
            Map.entry("compareAndExchangeAcquire", "(" + OBJECT + OBJECT + ")" + OBJECT),
            Map.entry("compareAndExchangeRelease", "(" + OBJECT + OBJECT + ")" + OBJECT),
            Map.entry("weakCompareAndSetAcquire", "(" + OBJECT + OBJECT + ")Z"),
            Map.entry("weakCompareAndSetRelease", "(" + OBJECT + OBJECT + ")Z"));

    /**
     * The {@code AtomicReferenceFieldUpdater} calls substituted; the hook is the name plus
     * {@code ReferenceUpdater}. {@code get}, a volatile read, acquires the store whose value it
     * returned (#741). The update and accumulate forms run as that get and the woven
     * compareAndSet, as the {@code AtomicReference} ones do (#1336).
     */
    static final Map<String, String> REFERENCE_UPDATER_FORMS = Map.of(
            "get", "(" + OBJECT + ")" + OBJECT,
            "set", "(" + OBJECT + OBJECT + ")V",
            "lazySet", "(" + OBJECT + OBJECT + ")V",
            "compareAndSet", "(" + OBJECT + OBJECT + OBJECT + ")Z",
            "getAndSet", "(" + OBJECT + OBJECT + ")" + OBJECT,
            "updateAndGet", "(" + OBJECT + "Ljava/util/function/UnaryOperator;)" + OBJECT,
            "getAndUpdate", "(" + OBJECT + "Ljava/util/function/UnaryOperator;)" + OBJECT,
            "accumulateAndGet", "(" + OBJECT + OBJECT + "Ljava/util/function/BinaryOperator;)" + OBJECT,
            "getAndAccumulate", "(" + OBJECT + OBJECT + "Ljava/util/function/BinaryOperator;)" + OBJECT);

    /**
     * The {@code AtomicReferenceArray} calls substituted; the hook is the name plus
     * {@code ReferenceArray}. {@code get} and {@code getAcquire} acquire the store of that element
     * whose value they returned (#741). The update, accumulate, exchange and weak-volatile forms
     * run as that get and the woven compareAndSet, as the {@code AtomicReference} ones do, and the
     * acquire and release flavours order the side they name (#1336);
     * {@code weakCompareAndSetPlain} and the deprecated {@code weakCompareAndSet} are left alone.
     */
    static final Map<String, String> REFERENCE_ARRAY_FORMS = Map.ofEntries(
            Map.entry("get", "(I)" + OBJECT),
            Map.entry("getAcquire", "(I)" + OBJECT),
            Map.entry("set", "(I" + OBJECT + ")V"),
            Map.entry("lazySet", "(I" + OBJECT + ")V"),
            Map.entry("setRelease", "(I" + OBJECT + ")V"),
            Map.entry("compareAndSet", "(I" + OBJECT + OBJECT + ")Z"),
            Map.entry("getAndSet", "(I" + OBJECT + ")" + OBJECT),
            Map.entry("updateAndGet", "(ILjava/util/function/UnaryOperator;)" + OBJECT),
            Map.entry("getAndUpdate", "(ILjava/util/function/UnaryOperator;)" + OBJECT),
            Map.entry("accumulateAndGet", "(I" + OBJECT + "Ljava/util/function/BinaryOperator;)" + OBJECT),
            Map.entry("getAndAccumulate", "(I" + OBJECT + "Ljava/util/function/BinaryOperator;)" + OBJECT),
            Map.entry("compareAndExchange", "(I" + OBJECT + OBJECT + ")" + OBJECT),
            Map.entry("weakCompareAndSetVolatile", "(I" + OBJECT + OBJECT + ")Z"),
            Map.entry("compareAndExchangeAcquire", "(I" + OBJECT + OBJECT + ")" + OBJECT),
            Map.entry("compareAndExchangeRelease", "(I" + OBJECT + OBJECT + ")" + OBJECT),
            Map.entry("weakCompareAndSetAcquire", "(I" + OBJECT + OBJECT + ")Z"),
            Map.entry("weakCompareAndSetRelease", "(I" + OBJECT + OBJECT + ")Z"));

    /**
     * The {@code AtomicStampedReference} calls substituted; the hook is the name plus
     * {@code StampedReference}. Its value is a (reference, stamp) pair: the reads acquire, the
     * stores release, and on a thread whose test has an {@code ABAProblemDetector} each runs through
     * it (#817).
     */
    static final Map<String, String> STAMPED_REFERENCE_FORMS = Map.of(
            "get", "([I)" + OBJECT,
            "getReference", "()" + OBJECT,
            "getStamp", "()I",
            "set", "(" + OBJECT + "I)V",
            "compareAndSet", "(" + OBJECT + OBJECT + "II)Z",
            "weakCompareAndSet", "(" + OBJECT + OBJECT + "II)Z",
            "attemptStamp", "(" + OBJECT + "I)Z");

    /**
     * The {@code AtomicMarkableReference} calls substituted; the hook is the name plus
     * {@code MarkableReference}. A (reference, mark) pair, on the terms of the stamped one, except that
     * no detector follows it: a mark has two values, so no {@code ABAProblemDetector} looks at it.
     */
    static final Map<String, String> MARKABLE_REFERENCE_FORMS = Map.of(
            "get", "([Z)" + OBJECT,
            "getReference", "()" + OBJECT,
            "isMarked", "()Z",
            "set", "(" + OBJECT + "Z)V",
            "compareAndSet", "(" + OBJECT + OBJECT + "ZZ)Z",
            "weakCompareAndSet", "(" + OBJECT + OBJECT + "ZZ)Z",
            "attemptMark", "(" + OBJECT + "Z)Z");
}
