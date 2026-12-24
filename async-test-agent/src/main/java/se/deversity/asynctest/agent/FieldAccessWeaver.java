package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDefinition;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Weaves an observation call in front of every field instruction in a method body, so a field
 * touched directly — the {@code count++} inside a method, which is the most common shape of a
 * real race — produces telemetry the detectors can see.
 *
 * <p><strong>Why this is not an {@link net.bytebuddy.asm.Advice}.</strong> {@code Advice} binds to
 * a <em>method</em> entry or exit, which is why the accessor weaving in
 * {@link AsyncTestAgent.ReadAccessAdvice} can only observe JavaBean getters and setters: a
 * {@code GETFIELD} in the middle of a method body is not a method call and has no entry to bind to.
 * Observing it requires visiting the instruction stream itself, which is what this wrapper does.
 *
 * <h4>Why this stays safe under retransformation</h4>
 * The inserted sequence pushes four stack slots ({@code long} thread id, the identifier
 * {@code String}, the {@code boolean} write flag) and consumes all of them in the
 * {@code recordAccess} call, so the operand stack is exactly as it was when the original field
 * instruction executes. Crucially it introduces <strong>no branches</strong>, so every stack map
 * frame in the method remains valid and only {@code maxStack} can grow. That is why
 * {@link ClassWriter#COMPUTE_MAXS} is sufficient and {@code COMPUTE_FRAMES} — which would have to
 * load classes to compute common supertypes, from inside an agent, on the class-loading path — is
 * never requested. It also adds no fields, methods or interfaces, which is the invariant that keeps
 * {@code disableClassFormatChanges()} valid on the dynamic-attach path.
 *
 * <p>The call-site rewrites keep the same rules. A substituted atomic, updater or {@code VarHandle}
 * call becomes one {@code INVOKESTATIC} that consumes exactly the operands the call consumed and
 * returns its result, plus one {@code POP} where a {@code VarHandle} call site declared no result,
 * and one {@code CHECKCAST} to the declared type after a {@code VarHandle} reference
 * {@code getAndSet} (#664). A JCTools {@code offer} is preceded by {@code DUP2, SWAP} and a static
 * call consuming the two copies; a {@code poll} is bracketed by a {@code DUP} of the queue before it
 * and {@code DUP_X1, SWAP} and a static call after it, which leave exactly the polled element. None
 * of them branch.
 *
 * <p>A {@code MONITORENTER} whose monitor was just read from an instance field, by
 * {@code ALOAD owner; GETFIELD; DUP; ASTORE} with no label between, is preceded by a {@code DUP} of
 * the monitor, an {@code ALOAD} of the owner's local, an {@code LDC} of the field and a static call
 * consuming the three (#793). Nothing between the {@code ALOAD} and the entry wrote that local or
 * could be jumped to, so it still holds the owner.
 *
 * <p>A volatile field instruction carries its value to the happens-before model as well (#742). A
 * store is preceded by a copy of its owner and value and a static call consuming the copies, so
 * the release comes before the value is visible; a load is bracketed by a {@code DUP} of the
 * receiver before it (none for a static field) and a copy of the loaded value under the owner and
 * a static call after it, so the acquire comes after the value is seen and matches the write that
 * stored it. Each value shape has its own hook overload, so nothing is boxed; a two-slot value
 * under a receiver is copied with category-2 forms of {@code DUP} and {@code POP}. Stack-neutral
 * and branch-free like the rest.
 *
 * <h4>What is deliberately not woven</h4>
 * <ul>
 *   <li>Fields whose <em>owner</em> is the JDK, Byte Buddy or this library. Without this a
 *       {@code System.out} read in user code would emit an event per call, and a field access
 *       inside {@code TelemetryRegistry} itself would recurse.</li>
 *   <li>{@code <clinit>}. Emitting from a static initialiser can force {@code TelemetryRegistry}
 *       to initialise in the middle of another class's initialisation, and circular class
 *       initialisation deadlocks rather than failing.</li>
 * </ul>
 *
 * <p>With field instructions woven, a {@code <clinit>} still gets two calls: one to
 * {@code ClassInitHooks.entered()} at its start and one to {@code exited()} before each return
 * (#1616). Methods it calls are woven like any other, and the library drops what they record
 * while the thread is inside, since the JVM publishes a static initializer's writes itself.
 * {@code ClassInitHooks} touches nothing but the JDK, so calling it cannot start the circular
 * initialisation above.
 *
 * @since 1.9.2
 */
final class FieldAccessWeaver {

    /** Internal name of the telemetry sink the woven call targets. */
    private static final String REGISTRY =
            "se/deversity/asynctest/telemetry/TelemetryRegistry";

    /** Internal name of the hooks bracketing a static initializer (#1616). */
    private static final String CLASS_INIT_HOOKS = "se/deversity/asynctest/telemetry/ClassInitHooks";

    /** Internal name of {@link Thread}. */
    private static final String THREAD = "java/lang/Thread";

    /** Internal names of the call-site owners whose spinlock calls are substituted (#554, #558). */
    private static final String VAR_HANDLE = "java/lang/invoke/VarHandle";
    private static final String INT_UPDATER = "java/util/concurrent/atomic/AtomicIntegerFieldUpdater";
    private static final String LONG_UPDATER = "java/util/concurrent/atomic/AtomicLongFieldUpdater";
    private static final String ATOMIC_INTEGER_ARRAY = "java/util/concurrent/atomic/AtomicIntegerArray";
    private static final String ATOMIC_LONG_ARRAY = "java/util/concurrent/atomic/AtomicLongArray";
    private static final String ATOMIC_BOOLEAN = "java/util/concurrent/atomic/AtomicBoolean";
    private static final String ATOMIC_INTEGER = "java/util/concurrent/atomic/AtomicInteger";
    private static final String ATOMIC_LONG = "java/util/concurrent/atomic/AtomicLong";

    /** Descriptors of the int functional forms, which the update and accumulate calls take. */
    private static final String UNARY = "Ljava/util/function/IntUnaryOperator;";
    private static final String BINARY = "Ljava/util/function/IntBinaryOperator;";

    /**
     * The {@code AtomicIntegerFieldUpdater} calls substituted, by name, with the exact descriptor
     * each is matched on; the hook is the name plus {@code IntUpdater} (#558, #658, #667).
     */
    private static final Map<String, String> INT_UPDATER_FORMS = Map.ofEntries(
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
    private static final Map<String, String> LONG_UPDATER_FORMS = Map.ofEntries(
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
    private static final Map<String, String> ATOMIC_INTEGER_ARRAY_FORMS = Map.ofEntries(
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
    private static final Map<String, String> ATOMIC_LONG_ARRAY_FORMS = Map.ofEntries(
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
    private static final Map<String, String> ATOMIC_BOOLEAN_FORMS = Map.ofEntries(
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
    private static final Map<String, String> ATOMIC_INTEGER_FORMS = Map.ofEntries(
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
    private static final Map<String, String> ATOMIC_LONG_FORMS = Map.ofEntries(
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

    /** Internal names of the reference slots whose offers and takes are substituted (#664). */
    private static final String ATOMIC_REFERENCE = "java/util/concurrent/atomic/AtomicReference";
    private static final String REFERENCE_UPDATER =
            "java/util/concurrent/atomic/AtomicReferenceFieldUpdater";
    private static final String REFERENCE_ARRAY = "java/util/concurrent/atomic/AtomicReferenceArray";

    private static final String STAMPED_REFERENCE = "java/util/concurrent/atomic/AtomicStampedReference";
    private static final String MARKABLE_REFERENCE = "java/util/concurrent/atomic/AtomicMarkableReference";

    /** The erased {@code Object} descriptor element the reference-slot tables are written in. */
    private static final String OBJECT = "Ljava/lang/Object;";

    /**
     * The {@code AtomicReference} calls substituted; the hook is the name plus {@code AtomicReference}.
     * The stores are offers (#664) and releases, and the two acquiring reads are acquires of the
     * store whose value they returned, the model a volatile field has (#741). The update,
     * accumulate, exchange and weak-volatile forms store with a volatile write too, and their
     * hooks run them as that read and that swap (#1334). The acquire and release flavours order
     * the side they name (#1336). {@code weakCompareAndSetPlain} and the deprecated
     * {@code weakCompareAndSet} have plain memory semantics and are left alone.
     */
    private static final Map<String, String> ATOMIC_REFERENCE_FORMS = Map.ofEntries(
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
    private static final Map<String, String> REFERENCE_UPDATER_FORMS = Map.of(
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
    private static final Map<String, String> REFERENCE_ARRAY_FORMS = Map.ofEntries(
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
    private static final Map<String, String> STAMPED_REFERENCE_FORMS = Map.of(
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
    private static final Map<String, String> MARKABLE_REFERENCE_FORMS = Map.of(
            "get", "([Z)" + OBJECT,
            "getReference", "()" + OBJECT,
            "isMarked", "()Z",
            "set", "(" + OBJECT + "Z)V",
            "compareAndSet", "(" + OBJECT + OBJECT + "ZZ)Z",
            "weakCompareAndSet", "(" + OBJECT + OBJECT + "ZZ)Z",
            "attemptMark", "(" + OBJECT + "Z)Z");

    /**
     * Owner prefixes (in internal, slash-separated form) whose fields are never woven: the
     * slash view of {@link AsyncTestAgent#IGNORED_PREFIXES}, derived so the two cannot drift
     * (#699). Deriving at class init also keeps the Shade-safe runtime assembly that list uses.
     */
    private static final String[] IGNORED_OWNERS = slashForm(AsyncTestAgent.IGNORED_PREFIXES);

    /** A plain loop, not a stream: a lambda here would spin a class during weaver class init. */
    private static String[] slashForm(List<String> dottedPrefixes) {
        String[] owners = new String[dottedPrefixes.size()];
        for (int i = 0; i < owners.length; i++) {
            owners[i] = dottedPrefixes.get(i).replace('.', '/');
        }
        return owners;
    }

    /** Tag meaning "this write did not put a knowable constant in the field". */
    static final int NOT_A_CONSTANT_WRITE = Integer.MIN_VALUE;

    /**
     * The tag of an access to a field its method caches a computed value in
     * ({@link SingleCheckCacheAnalysis}); a store with it carries the value in the stored-identity
     * slot (#1252). {@code AtomicityValidator} and {@code TelemetryEventBuffer} read the same number.
     */
    static final int SINGLE_CHECK_CACHE = Integer.MIN_VALUE + 1;

    private FieldAccessWeaver() {}

    /**
     * {@return an ASM visitor wrapper that instruments every field instruction in every declared
     * method}
     *
     * <p>{@link ClassWriter#COMPUTE_MAXS} is merged into the writer flags because the inserted
     * sequence raises the operand-stack high-water mark; see the class javadoc for why frames do
     * not need recomputing.
     */
    static AsmVisitorWrapper visitor() {
        return visitor(true);
    }

    /**
     * {@return a visitor wrapper that always weaves monitor instructions, and weaves field
     * instructions only when asked}
     *
     * <p>The two are separable because they answer to different options and to different
     * questions. Field instructions are what {@code fields=true} buys. Monitor instructions are
     * what makes any lock-aware detector able to tell guarded code from racing code, so every mode
     * that records an access needs them: {@code collections=true} without them would report a
     * {@code HashMap} guarded by a {@code synchronized} block as unguarded, and reporting correct
     * code is the failure mode a stress-test library can least afford.
     *
     * @param weaveFieldInstructions whether {@code GETFIELD} and {@code PUTFIELD} are observed too
     */
    static AsmVisitorWrapper visitor(boolean weaveFieldInstructions) {
        return new ClassLevelWrapper(weaveFieldInstructions, false);
    }

    /**
     * {@return a visitor wrapper as {@link #visitor(boolean)}, which also substitutes a store the
     * class's bytes show was not built from an atomic read (#1187)}
     *
     * <p>The bytes analysed are the ones this wrapper is handed, buffered whole before any method is
     * woven, not the class file the loader holds: an earlier transformer may have added or removed
     * stores, and the weaver matches a store to its verdict by ordinal, so verdicts from any other
     * copy would land on the wrong stores (#1191). A class the analysis fails on is woven as by
     * {@link #visitor(boolean)}.
     *
     * @param weaveFieldInstructions whether {@code GETFIELD} and {@code PUTFIELD} are observed too
     */
    static AsmVisitorWrapper visitorAnalysingStores(boolean weaveFieldInstructions) {
        return new ClassLevelWrapper(weaveFieldInstructions, true);
    }

    /**
     * Visits every method of a type, including its type initializer.
     *
     * <p>{@code AsmVisitorWrapper.ForDeclaredMethods} does not offer the type initializer, and that
     * is the one place a class binds a {@code VarHandle} or an atomic updater to a field. Missing
     * it means missing the only static evidence that a field belongs to a lock-free protocol, which
     * is the difference between staying quiet about such a field and reporting every access to it.
     *
     * <p>The initializer is visited and never woven: class initialisation already runs under the
     * JVM's own lock, so recording accesses there buys nothing.
     */
    private record ClassLevelWrapper(boolean weaveFieldInstructions,
                                     boolean analyseStores) implements AsmVisitorWrapper {

        private static final FlagTakeAnalysis.Takes NO_TAKES = new FlagTakeAnalysis.Takes();

        @Override
        public int mergeWriter(int flags) {
            return flags | ClassWriter.COMPUTE_MAXS;
        }

        @Override
        public int mergeReader(int flags) {
            return flags;
        }

        @Override
        public ClassVisitor wrap(TypeDescription instrumentedType,
                                 ClassVisitor classVisitor,
                                 Implementation.Context implementationContext,
                                 TypePool typePool,
                                 FieldList<FieldDescription.InDefinedShape> fields,
                                 MethodList<?> methods,
                                 int writerFlags,
                                 int readerFlags) {
            // Only a synchronized instance method, a stream's (#1982) and a synchronizer's (#2271) load
            // local 0, so only a class with one needs reading for a store there before it is woven (#1416).
            boolean stream = WrappedStreamBracket.isStream(instrumentedType);
            boolean synchronizer = SynchronizerBracket.isSynchronizer(instrumentedType);
            boolean scanLocalZero = stream || synchronizer || methods.stream()
                    .anyMatch(method -> method.isSynchronized() && !method.isStatic());
            boolean scanCaches = weaveFieldInstructions && fields.stream().anyMatch(field ->
                    SingleCheckCacheAnalysis.canBeCache(field.getModifiers(), field.getDescriptor()));
            if (!analyseStores && !scanLocalZero && !weaveFieldInstructions) {
                return weaving(instrumentedType, classVisitor, typePool, false, false, Map.of(), Set.of(), Map.of(),
                        Map.of());
            }
            // Buffer the class as handed to us, analyse exactly those bytes, then replay them into
            // the weaving visitor with the reader flags the rest of the chain expects (#1191). A
            // method grown past 32 KB is rewritten with the raised frame limits (#1992).
            ClassWriter buffer = FrameComputeLimits.raised(new ClassWriter(0));
            return new ClassVisitor(Opcodes.ASM9, buffer) {
                @Override
                public void visitEnd() {
                    super.visitEnd();
                    byte[] bytes = buffer.toByteArray();
                    new ClassReader(bytes).accept(
                            weaving(instrumentedType, classVisitor, typePool, stream, synchronizer,
                                    analyseStores ? storeVerdicts(bytes) : Map.of(),
                                    scanLocalZero ? methodsOverwritingThis(bytes) : Set.of(),
                                    scanCaches ? singleCheckCaches(bytes) : Map.of(),
                                    weaveFieldInstructions ? flagTakes(bytes) : Map.of()),
                            readerFlags);
                }
            };
        }

        /**
         * {@return per method, whether each atomic store was built from a read; empty when the
         * analysis fails, which weaves every store as derived, the rule before #1187}
         */
        private static Map<String, List<Boolean>> storeVerdicts(byte[] bytes) {
            try {
                return AtomicStoreTaintAnalysis.derivedByMethod(bytes);
            } catch (RuntimeException | LinkageError e) {
                return Map.of();
            }
        }

        /**
         * {@return per method, the fields it caches a computed value in (#1252); empty when the
         * analysis fails, which keeps every finding on them}
         */
        private static Map<String, Set<String>> singleCheckCaches(byte[] bytes) {
            try {
                return SingleCheckCacheAnalysis.cachesByMethod(bytes);
            } catch (RuntimeException | LinkageError e) {
                return Map.of();
            }
        }

        /** {@return per method, the flag stores that take a flag (#2270, #2273); empty when the analysis fails} */
        private static Map<String, FlagTakeAnalysis.Takes> flagTakes(byte[] bytes) {
            try {
                return FlagTakeAnalysis.takesByMethod(bytes);
            } catch (RuntimeException | LinkageError e) {
                return Map.of();
            }
        }

        /**
         * {@return name plus descriptor of each instance method that stores into
         * local 0, where {@code this} arrives}
         */
        private static Set<String> methodsOverwritingThis(byte[] bytes) {
            Set<String> overwriting = new java.util.HashSet<>();
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public @Nullable MethodVisitor visitMethod(int access, String name, String descriptor,
                                                           @Nullable String signature,
                                                           String @Nullable [] exceptions) {
                    if ((access & Opcodes.ACC_STATIC) != 0) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitVarInsn(int opcode, int varIndex) {
                            if (varIndex == 0 && opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
                                overwriting.add(name + descriptor);
                            }
                        }

                        @Override
                        public void visitIincInsn(int varIndex, int increment) {
                            if (varIndex == 0) {
                                overwriting.add(name + descriptor);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return overwriting;
        }

        private ClassVisitor weaving(TypeDescription instrumentedType, ClassVisitor classVisitor,
                                     TypePool typePool, boolean stream, boolean synchronizer,
                                     Map<String, List<Boolean>> storeVerdicts,
                                     Set<String> overwriteThis, Map<String, Set<String>> caches,
                                     Map<String, FlagTakeAnalysis.Takes> flagTakes) {
            return new ClassVisitor(Opcodes.ASM9, classVisitor) {

                /* The class being woven, and whether its version supports {@code ldc} of a class. */
                private String internalName = instrumentedType.getInternalName();
                private boolean classConstantsUsable = true;
                private @Nullable String superClass;

                @Override
                public void visit(int version, int access, String name, String signature,
                                  String superName, String[] interfaces) {
                    internalName = name;
                    superClass = superName;
                    // ldc of a class constant needs a 49.0 (Java 5) class file. Older files get
                    // null where a class object would have gone, which loses only the probes that
                    // need one; everything else is unchanged.
                    classConstantsUsable = (version & 0xFFFF) >= Opcodes.V1_5;
                    super.visit(version, access, name, signature, superName, interfaces);
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor delegate =
                            super.visitMethod(access, name, descriptor, signature, exceptions);
                    boolean typeInitializer = "<clinit>".equals(name);
                    boolean synchronizedMethod = (access & Opcodes.ACC_SYNCHRONIZED) != 0;
                    boolean staticMethod = (access & Opcodes.ACC_STATIC) != 0;
                    List<Boolean> verdicts = storeVerdicts.getOrDefault(name + descriptor, List.of());
                    // A synchronized instance method's monitor is loaded from local 0 at entry and
                    // before each return. Generated code may store something else there, which that
                    // load would hand on as the monitor or fail to verify on, so such a method is
                    // woven without its monitor (#1416).
                    boolean monitorLoadsFromThis = synchronizedMethod
                            && !(!staticMethod && overwriteThis.contains(name + descriptor));
                    if (typeInitializer && weaveFieldInstructions) {
                        delegate = new ClassInitBracket(delegate);
                    }
                    delegate = PoolHandOffWeaver.factoryCallback(delegate, staticMethod, name, descriptor); // (#2208)
                    delegate = PoolHandOffWeaver.borrowOverride(delegate, staticMethod, superClass, name,
                            descriptor, typePool); // (#2209)
                    delegate = PoolHandOffWeaver.borrowStarts(delegate, access); // (#2209 review)
                    if (stream && !overwriteThis.contains(name + descriptor)) {
                        delegate = WrappedStreamBracket.around(delegate, access, name);
                    }
                    if (synchronizer && !overwriteThis.contains(name + descriptor)) {
                        delegate = SynchronizerBracket.around(delegate, access, name, descriptor);
                    }
                    boolean weaveInstructions = weaveFieldInstructions && !typeInitializer;
                    MethodVisitor accesses = new FieldAccessMethodVisitor(delegate,
                            weaveInstructions, typePool,
                            "<init>".equals(name), monitorLoadsFromThis, staticMethod,
                            internalName, classConstantsUsable, verdicts,
                            caches.getOrDefault(name + descriptor, Set.of()),
                            flagTakes.getOrDefault(name + descriptor, NO_TAKES));
                    return weaveInstructions ? new CountedUpWeaver(accesses) : accesses; // (#2266)
                }
            };
        }
    }

    /**
     * Calls {@code ClassInitHooks.entered()} at the start of a static initializer and
     * {@code exited()} before each of its returns (#1616). Both take and leave nothing on the
     * stack, so no frame changes.
     */
    private static final class ClassInitBracket extends MethodVisitor {

        ClassInitBracket(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_INIT_HOOKS, "entered", "()V", false);
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.RETURN) {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_INIT_HOOKS, "exited", "()V", false);
            }
            super.visitInsn(opcode);
        }
    }

    /**
     * {@return whether a field owned by {@code owner} should be observed}
     *
     * @param owner the field owner in internal, slash-separated form
     */
    static boolean shouldWeave(String owner) {
        for (String ignored : IGNORED_OWNERS) {
            if (owner.startsWith(ignored)) {
                return false;
            }
        }
        return true;
    }

    /** A call substitution: the registry hook and the static descriptor it is invoked with. */
    record Substitution(String hook, String descriptor) { }

    /**
     * {@return whether a call of {@code AtomicInteger.name(descriptor)} through a subclass is
     * substituted (#2105)}; for tests, which pin that every such form is {@code final}
     */
    static boolean substitutedOnSubclasses(String name, String descriptor) {
        return FieldAccessMethodVisitor.substitutedOnSubclasses(name, descriptor);
    }

    /**
     * {@return whether a call of {@code AtomicLong.name(descriptor)} through a subclass is
     * substituted (#2105)}; for tests, which pin that every such form is {@code final}
     */
    static boolean substitutedOnLongSubclasses(String name, String descriptor) {
        return FieldAccessMethodVisitor.substitutedOnLongSubclasses(name, descriptor);
    }

    /**
     * {@return the substitution the weaver makes for an {@code invokevirtual} of
     * {@code owner.name(descriptor)}, or {@code null} when the call is left alone}
     *
     * <p>For tests: the hook is emitted by name and descriptor, so a table entry whose hook the
     * registry lacks compiles, weaves, and fails only when the user's code runs the call, with a
     * {@code NoSuchMethodError}.
     */
    static @Nullable Substitution spinLockSubstitution(String owner, String name,
                                                       String descriptor) {
        String hook = FieldAccessMethodVisitor.spinLockHook(Opcodes.INVOKEVIRTUAL, owner, name,
                descriptor);
        return hook == null ? null : new Substitution(hook,
                FieldAccessMethodVisitor.spinLockHookDescriptor(owner, hook, descriptor));
    }

    /**
     * {@return the reference-slot substitution the weaver makes for an {@code invokevirtual} of
     * {@code owner.name(descriptor)}, or {@code null} when the call is left alone (#664)}
     *
     * <p>For tests, for the reason {@link #spinLockSubstitution} gives.
     */
    static @Nullable Substitution referenceSlotSubstitution(String owner, String name,
                                                            String descriptor) {
        String hook = FieldAccessMethodVisitor.referenceSlotHook(Opcodes.INVOKEVIRTUAL, owner, name,
                descriptor);
        return hook == null ? null : new Substitution(hook,
                FieldAccessMethodVisitor.referenceSlotHookDescriptor(owner, hook, descriptor));
    }

    /**
     * {@return the identifier reported for {@code owner.name}}; the weaver passes the class that
     * declares the field as {@code owner}, not the instruction's (#813)
     *
     * <p>Dotted form, matching what {@code TelemetryBridge.fieldIdentifier} expects, so a direct
     * field access and a woven accessor for the same field land under one key and a detector can
     * correlate a read on one thread with a write on another. Computed at weave time and emitted
     * as a constant-pool string, so the hot path allocates nothing.
     */
    static String identifier(String owner, String name) {
        return owner.replace('/', '.') + '.' + name;
    }

    /**
     * Emits {@code TelemetryRegistry.recordAccess(Thread.currentThread().threadId(), id, isWrite)}
     * immediately before each field instruction, leaving the original instruction in place.
     */
    private static final class FieldAccessMethodVisitor extends MethodVisitor {

        private final boolean weaveFieldInstructions;

        /**
         * Whether each atomic store of this method, in order, was derived from an atomic read (#1187).
         * Empty when the class's bytes were not read, which leaves every store on the old hook.
         */
        private final List<Boolean> storeVerdicts;

        /** Which stores of a boolean instance field take it, by their place in the method (#2270). */
        private final FlagTakeAnalysis.Takes flagTakes;

        /** How many stores of a boolean instance field have been visited. */
        private int flagStores;

        /** Names of this class's fields the method caches a computed value in (#1252). */
        private final Set<String> singleCheckCaches;

        /** How many atomic stores this method has visited so far: the ordinal of the next one. */
        private int atomicStores;

        private final TypePool typePool;

        /**
         * Fields this method has already read, and the constant sitting on the stack, if any.
         *
         * <p>Together they answer the only question worth asking about a constant write: could it
         * be the "act" half of a check-then-act? A method that writes {@code true} without ever
         * having read the field cannot be checking it, so no interleaving of such writes can
         * change what any thread decides. A method that read the field first might well be
         * {@code if (!initialized) initialized = true}, which is a real bug, so seeing the read
         * disqualifies the write. The visitor is per method and instructions arrive in order,
         * which is what makes the read-before-write question answerable while streaming.
         */
        private final Set<String> fieldsReadInThisMethod = new java.util.HashSet<>();

        /** The int-valued constant the previous instruction pushed, or {@code null}. */
        private @Nullable Integer pendingConstant;

        /** Non-volatile fields this method has written, in order, awaiting a volatile write. */
        private final List<String> plainWritesInThisMethod = new java.util.ArrayList<>();

        /** Whether this method has already read a volatile field of the same owner. */
        private final Set<String> ownersWithVolatileReadInThisMethod =
                new java.util.HashSet<>();

        /**
         * The two publication facts above as they stood at each jump to a label not yet visited, by
         * label, so that a label meets the paths that reach it rather than the instruction listed
         * before it (#1416). Writes meet by union: a volatile write after the join publishes a write
         * any path made. Volatile reads meet by intersection: a plain read after the join is ordered
         * only when every path read the volatile.
         */
        private final Map<Label, FlowFacts> factsAtTarget = new java.util.HashMap<>();

        /** Labels already visited: a jump back to one carries nothing forward. */
        private final Set<Label> visitedLabels = new java.util.HashSet<>();

        /** Whether the instruction just visited can run on into the next one. */
        private boolean fallsThrough = true;

        /** Recent class and string constants, for reading atomic-updater bindings off the stack. */
        private final java.util.Deque<Object> recentConstants = new java.util.ArrayDeque<>();

        /**
         * How much of {@code ALOAD owner; GETFIELD reference; DUP; ASTORE} the instructions just
         * visited match: 0 for none, then one more per instruction. javac compiles
         * {@code synchronized (owner.field)} to that shape before its {@code MONITORENTER}, and
         * at a full match the owner is still in its local, so it can be loaded again for the hook
         * (#793). Every other visit resets it, a label above all: a jump to one could arrive with
         * another monitor on the stack and anything in the owner's local.
         */
        private int monitorFieldStep;

        /** The local the matched {@code ALOAD} read the owner from. */
        private int monitorOwnerLocal = -1;

        /** The matched field as the hook names it, {@code "Service.lock"}. */
        private @Nullable String monitorFieldKey;

        /**
         * Whether {@code this} is still uninitialised, which is true inside a constructor until the
         * super constructor has run.
         *
         * <p>Before that call the verifier types {@code this} as {@code uninitializedThis} and
         * refuses to pass it to any method, so lifting its identity there produces a class that
         * will not load. Guava's {@code Joiner$3} constructor is one of many that writes a field in
         * that window. Those writes record identity 0, the same "not known" every non-agent caller
         * uses, and everything after the super call records normally.
         *
         * <p>The super call is the first {@code INVOKESPECIAL <init>} with no {@code NEW} of its own
         * still open: a helper built in its arguments, or in a prologue before it (JEP 513, Kotlin,
         * generated code), closes its own {@code NEW} first, and taking that call for the super
         * call wove a hook that handed {@code uninitializedThis} on (#1412).
         */
        private boolean thisIsUninitialised;

        /** {@code NEW}s visited in a constructor before its super call and not yet initialised. */
        private int openNewsBeforeSuperCall;

        /**
         * Whether this method is a constructor, in which case its writes to {@code this} are
         * construction, not mutation.
         *
         * <p>A constructor's writes happen before the object is published, so they cannot be the
         * "act" of a check-then-act and no other thread can have observed the field's earlier
         * value. Recording them makes every immutable object look mutated: {@code seed} on a hash
         * function and {@code elements} on an ImmutableSet are final fields written once and then
         * read by every thread, which reads as one writer and six readers on shared state.
         *
         * <p>What this gives up is the unsafe-publication bug, where a reference escapes mid
         * construction. That is a different defect from the one this detector claims to find, and
         * paying for it with a finding on every immutable object is not a trade worth making.
         */
        private final boolean insideConstructor;

        /** Whether the enclosing method is {@code synchronized}, and how its monitor is named. */
        private final boolean methodSynchronized;
        private final boolean methodStatic;
        private final String classInternalName;
        private final boolean classConstantsUsable;

        FieldAccessMethodVisitor(MethodVisitor delegate, boolean weaveFieldInstructions,
                                 TypePool typePool, boolean constructor,
                                 boolean methodSynchronized, boolean methodStatic,
                                 String classInternalName, boolean classConstantsUsable,
                                 List<Boolean> storeVerdicts, Set<String> singleCheckCaches,
                                 FlagTakeAnalysis.Takes flagTakes) {
            super(Opcodes.ASM9, delegate);
            this.storeVerdicts = storeVerdicts;
            this.flagTakes = flagTakes;
            this.singleCheckCaches = singleCheckCaches;
            this.weaveFieldInstructions = weaveFieldInstructions;
            this.typePool = typePool;
            this.thisIsUninitialised = constructor;
            this.insideConstructor = constructor;
            this.methodSynchronized = methodSynchronized;
            this.methodStatic = methodStatic;
            this.classInternalName = classInternalName;
            this.classConstantsUsable = classConstantsUsable;
        }

        /**
         * Pushes the monitor an {@code ACC_SYNCHRONIZED} method holds, or {@code null}.
         *
         * <p>A {@code synchronized} method compiles to a flag and no instruction, so the monitor
         * weaving that sees every {@code synchronized} block sees nothing here. Being inside the
         * method is proof the monitor is held, which is why no probe is needed: {@code this} for
         * an instance method, the declaring class for a static one. Constructors cannot carry the
         * flag, so {@code ALOAD 0} here never loads an uninitialised {@code this}.
         */
        private void pushMethodMonitor() {
            if (!methodSynchronized) {
                super.visitInsn(Opcodes.ACONST_NULL);
            } else if (!methodStatic) {
                super.visitVarInsn(Opcodes.ALOAD, 0);
            } else if (classConstantsUsable) {
                super.visitLdcInsn(Type.getObjectType(classInternalName));
            } else {
                super.visitInsn(Opcodes.ACONST_NULL);
            }
        }

        /** {@link #declaringOwner} answers already given in this method, keyed by owner and name. */
        private final Map<String, String> declaringOwners = new java.util.HashMap<>();

        /**
         * {@return the internal name of the class that declares field {@code name}, looked up
         * from {@code owner}, or {@code owner} when it cannot be resolved}
         *
         * <p>javac names a field instruction by the static type of its qualifier, so one field
         * written through a subclass reference and read through the superclass's carries two
         * owners. The identifier names the declaring class instead, so the two accesses meet under
         * one key, and a subclass field that shadows its superclass's keeps a key of its own: the
         * happens-before model no longer has to match fields by simple name, which let one stand in
         * for the other (#813). Resolved at weave time and emitted as a constant, so the hot path
         * pays nothing.
         */
        private String declaringOwner(String owner, String name) {
            return declaringOwners.computeIfAbsent(owner + '.' + name, key -> {
                try {
                    TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
                    for (TypeDefinition current = type; current != null; current = current.getSuperClass()) {
                        for (FieldDescription.InDefinedShape field
                                : current.asErasure().getDeclaredFields()) {
                            if (field.getName().equals(name)) {
                                return current.asErasure().getInternalName();
                            }
                        }
                    }
                } catch (RuntimeException e) { // NOPMD - an unresolvable type keeps the instruction's owner
                    return owner;
                }
                return owner;
            });
        }

        /** {@link #atomicIntegerOwner} answers already given in this method: the base type an owner resolves to, keyed by owner. */
        private final Map<String, String> atomicIntegerOwners = new java.util.HashMap<>();

        /**
         * {@return {@code AtomicInteger} or {@code AtomicLong} when this call is one of its
         * {@code final} substituted forms made through a subclass, else {@code owner}}
         *
         * <p>javac names a call by the static type of its receiver, so {@code this.getAndIncrement()}
         * in a class that extends {@code AtomicInteger} (RxJava's {@code BasicIntQueueDisposable}, a
         * work-in-progress counter of its own) carries the subclass as its owner, and the exact-owner
         * tables left it alone (#2105). The subclass is resolved through the type pool at weave time,
         * as {@link #declaringOwner} resolves a field. Only a form {@code AtomicInteger} declares
         * {@code final} is substituted this way: no subclass can override it, so the hook runs exactly
         * the code the call would have. {@code intValue} and {@code longValue} are not final, and an
         * override in a subclass of the call's owner is invisible here, so those calls stay as they
         * are ({@code SpinLockHookTableTest} pins the split). A class that extends {@code AtomicLong}
         * is resolved the same way, against {@code AtomicLong}'s own {@code final} forms (#2105). A
         * JDK owner and an owner the pool cannot resolve keep the instruction's owner, which leaves the
         * call alone.
         */
        private String atomicIntegerOwner(int opcode, String owner, String name, String descriptor) {
            boolean onInt = substitutedOnSubclasses(name, descriptor);
            boolean onLong = substitutedOnLongSubclasses(name, descriptor);
            if (opcode != Opcodes.INVOKEVIRTUAL || ATOMIC_INTEGER.equals(owner) || ATOMIC_LONG.equals(owner)
                    || owner.startsWith("java/") || owner.startsWith("[") || !(onInt || onLong)) {
                return owner;
            }
            String base = atomicIntegerOwners.computeIfAbsent(owner, key -> {
                try {
                    TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
                    for (TypeDefinition current = type; current != null; current = current.getSuperClass()) {
                        String internal = current.asErasure().getInternalName();
                        if (ATOMIC_INTEGER.equals(internal) || ATOMIC_LONG.equals(internal)) {
                            return internal;
                        }
                    }
                } catch (RuntimeException e) { // NOPMD - an unresolvable type keeps the instruction's owner
                    return owner;
                }
                return owner;
            });
            if ((ATOMIC_INTEGER.equals(base) && onInt) || (ATOMIC_LONG.equals(base) && onLong)) {
                return base;
            }
            return owner;
        }

        /** {@link #staticOwner} answers already given in this method, keyed by owner and name. */
        private final Map<String, String> staticOwners = new java.util.HashMap<>();

        /**
         * {@return the class a static field's hooks name as its owner: the declaring class when this
         * class can load it as a constant, else the instruction's owner}
         *
         * <p>javac names a static field instruction by its qualifying type, so a static volatile
         * declared on {@code Base} and written as {@code Base.f} but read as {@code Sub.f} handed
         * {@code volatileStore} one class and {@code volatileLoad} another, and the read acquired
         * nothing; the same split made one static field look like two objects to the race
         * detectors (#1362). A package-private declaring class in another package cannot be loaded
         * with {@code LDC} from here, which would throw {@code IllegalAccessError}, so there the
         * instruction's owner is kept, and {@code TelemetryRegistry.staticOwner} maps it back to the
         * class the field's identifier names (#1396).
         */
        private String staticOwner(String owner, String name) {
            return staticOwners.computeIfAbsent(owner + '.' + name, key -> {
                String declaring = declaringOwner(owner, name);
                return (declaring.equals(owner) || loadableFromHere(declaring)) ? declaring : owner;
            });
        }

        /** {@return whether this class may load {@code internalName} as a class constant} */
        private boolean loadableFromHere(String internalName) {
            if (packageOf(internalName).equals(packageOf(classInternalName))) {
                return true;
            }
            try {
                TypeDescription type = typePool.describe(internalName.replace('/', '.')).resolve();
                return (type.getActualModifiers(false) & Opcodes.ACC_PUBLIC) != 0;
            } catch (RuntimeException e) { // NOPMD - an unresolvable type is not known to be loadable
                return false;
            }
        }

        private static String packageOf(String internalName) {
            int slash = internalName.lastIndexOf('/');
            return slash < 0 ? "" : internalName.substring(0, slash);
        }

        /**
         * {@return whether {@code owner.name} is declared {@code volatile}}
         *
         * <p>Resolved here, at weave time, and emitted as a constant, so the hot path pays
         * nothing. A field that cannot be resolved reads as non-volatile, which keeps the previous
         * behaviour: the flag can only ever suppress a finding, so failing to find it must leave
         * the finding standing.
         */
        private boolean isVolatile(String owner, String name) {
            try {
                TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
                for (TypeDefinition current = type; current != null; current = current.getSuperClass()) {
                    for (FieldDescription.InDefinedShape field
                            : current.asErasure().getDeclaredFields()) {
                        if (field.getName().equals(name)) {
                            return field.isVolatile();
                        }
                    }
                }
            } catch (RuntimeException e) { // NOPMD - an unresolvable type is not a weaving failure
                return false;
            }
            return false;
        }

        /**
         * Declares the monitor a {@code synchronized} block is about to take or release.
         *
         * <p>Without this the agent-fed detectors have no lock model at all: weaving captures
         * which field was touched and on which thread, and {@code synchronized} emits no callback
         * of its own, so a field guarded by a monitor in production code recorded identically to
         * a racing one. The objectref is already on the stack at both instructions, which is why
         * this needs no field-owner capture: {@code DUP} it, hand it to the registry, and let the
         * per-thread lockset answer for every access inside the block.
         *
         * <p>Stack-neutral and branch-free, like the field weaving below: {@code DUP} pushes one
         * slot and the {@code void} call consumes it, so the monitor instruction that follows
         * still sees exactly its own objectref, every stack map frame stays valid, and only
         * {@code maxStack} grows. The call is emitted <em>before</em> the instruction in both
         * cases, so a lock reads as held just before it truly is and released just before it
         * truly is; the declaring thread cannot record an access inside either window, because it
         * is the thread executing these instructions. The compiler's exception-path
         * {@code MONITOREXIT} is woven the same way, so an exception leaving a synchronized block
         * still releases.
         */
        @Override
        public void visitInsn(int opcode) {
            noteConstant(opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5
                    ? opcode - Opcodes.ICONST_0 : null);
            if (opcode == Opcodes.MONITORENTER && monitorFieldStep == 4 && monitorFieldKey != null) {
                // The monitor, the owner reloaded from the local the shape read it from, and the
                // field, consumed by a void call: the MONITORENTER still finds its monitor (#793).
                MonitorFieldWeaver.enteringFieldMonitor(mv, monitorOwnerLocal, monitorFieldKey);
            }
            monitorFieldStep = opcode == Opcodes.DUP && monitorFieldStep == 2 ? 3 : 0;
            if (opcode == Opcodes.MONITORENTER || opcode == Opcodes.MONITOREXIT) {
                String hook = opcode == Opcodes.MONITORENTER ? "monitorEntered" : "monitorExited";
                super.visitInsn(Opcodes.DUP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, hook,
                        "(Ljava/lang/Object;)V", false);
            }
            if (opcode == Opcodes.AASTORE && weaveFieldInstructions) {
                // The release half of a hand-off through an array slot under a lock (#1596), woven
                // everywhere since a helper may run under its caller's lock (#1815):
                // array, index, value -> array, index, array, value, which the hook consumes and
                // gives the value back, so the store finds what it would have.
                super.visitInsn(Opcodes.DUP_X2);   // a, i, v -> v, a, i, v
                super.visitInsn(Opcodes.POP);      //         -> v, a, i
                super.visitInsn(Opcodes.DUP2_X1);  //         -> a, i, v, a, i
                super.visitInsn(Opcodes.POP);      //         -> a, i, v, a
                super.visitInsn(Opcodes.SWAP);     //         -> a, i, a, v
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "guardedElementStore",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
            } else if (opcode == Opcodes.AALOAD && weaveFieldInstructions) {
                // The acquire half: array, index -> array, value, with a copy of the array under
                // the load for the call after it, which leaves the value as the load left it.
                super.visitInsn(Opcodes.SWAP);     // a, i -> i, a
                super.visitInsn(Opcodes.DUP_X1);   //      -> a, i, a
                super.visitInsn(Opcodes.SWAP);     //      -> a, a, i
                super.visitInsn(Opcodes.AALOAD);   //      -> a, v
                super.visitInsn(Opcodes.DUP_X1);   //      -> v, a, v
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "guardedElementLoad",
                        "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
                return;
            }
            if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN && methodMonitorLoadable()) {
                // The release half of visitCode's entry: the monitor, then a call consuming it,
                // above the value being returned, which the return then finds where it was.
                pushMethodMonitor();
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "methodMonitorExited",
                        "(Ljava/lang/Object;)V", false);
            }
            super.visitInsn(opcode);
            if ((opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) || opcode == Opcodes.ATHROW) {
                fallsThrough = false;
            }
        }

        /**
         * Declares the monitor of a {@code synchronized} method at its entry, the way
         * {@link #visitInsn} declares a block's at its {@code MONITORENTER} (#822).
         *
         * <p>The flag takes the monitor before the first instruction runs, so the lockset holds it
         * for the whole body and everything the body calls: a helper, another object's method, a
         * static method or a lambda body, none of which can name this monitor themselves. Each
         * return releases it again. A load and a static call consuming it, no branch and no
         * handler, so only {@code maxStack} grows. An exception leaving the method passes no
         * return and releases nothing here; catching it would take a handler, and a handler needs
         * frames. {@code HeldLocks} re-confirms such an entry with {@code Thread.holdsLock}
         * whenever the set is read instead.
         */
        @Override
        public void visitCode() {
            super.visitCode();
            if (methodMonitorLoadable()) {
                pushMethodMonitor();
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "methodMonitorEntered",
                        "(Ljava/lang/Object;)V", false);
            }
        }

        /** {@return whether this is a {@code synchronized} method whose monitor can be loaded} */
        private boolean methodMonitorLoadable() {
            return methodSynchronized && (!methodStatic || classConstantsUsable);
        }
        @Override
        public void visitIntInsn(int opcode, int operand) {
            monitorFieldStep = 0;
            noteConstant(opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH ? operand : null);
            super.visitIntInsn(opcode, operand);
        }

        /**
         * Notices a field being bound to a {@code VarHandle} or an atomic field updater.
         *
         * <p>Such a field is mutated by a lock-free protocol whose correctness comes from
         * compare-and-swap and from the algorithm's own reasoning, not from any lock. Guava's
         * waiter list is the case that made this necessary and says so in its own source: "non-
         * volatile write to the next field. Should be made visible by a subsequent CAS". An Eraser
         * lockset has nothing to intersect there and no basis for a verdict, so the honest answer
         * is to say nothing about that field rather than to report every access to it.
         *
         * <p>The binding is read from the constants the call site pushes: the field name is the
         * string, and the owner is the first class literal, which holds for
         * {@code findVarHandle(Owner.class, "f", Type.class)},
         * {@code newUpdater(Owner.class, Type.class, "f")} and
         * {@code Owner.class.getDeclaredField("f")} alike.
         */
        private @Nullable String noteAtomicBinding(String name) {
            if (!"findVarHandle".equals(name) && !"newUpdater".equals(name)
                    && !"getDeclaredField".equals(name)) {
                return null;
            }
            String fieldName = null;
            String ownerType = null;
            for (Object constant : recentConstants) {
                if (constant instanceof String text && fieldName == null) {
                    fieldName = text;
                } else if (constant instanceof Type type
                        && type.getSort() == Type.OBJECT) {
                    ownerType = type.getInternalName();
                }
            }
            if (fieldName != null && ownerType != null) {
                String field = identifier(ownerType, fieldName);
                // Both, because neither alone is enough. The emitted call resolves the registry
                // from the woven class's own loader, which is the copy the detectors read, but it
                // only fires if that class initialises after the agent attached. The weave-time
                // call always happens but lands in whichever copy the agent's loader sees, and
                // under a test runner with an isolated classloader that is a different one.
                super.visitLdcInsn(field);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "atomicallyManaged",
                        "(Ljava/lang/String;)V", false);
                AtomicFieldRegistry.record(field);
                return field;
            }
            return null;
        }

        @Override
        public void visitLdcInsn(Object value) {
            monitorFieldStep = 0;
            recentConstants.addFirst(value);
            while (recentConstants.size() > 4) {
                recentConstants.removeLast();
            }
            // Only int-shaped constants are trusted. A String or a long could collide or tear the
            // reasoning, and the flag may only ever suppress a finding, so anything unclear must
            // read as "not a constant".
            noteConstant(value instanceof Integer i ? i : null);
            super.visitLdcInsn(value);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            if (InterruptHandlerWeaver.isProbe(opcode, owner, name, descriptor)) {
                // The interrupt weaver's probe takes and leaves nothing: the constants and the
                // field just read stay bound to the call after it (#2117 review).
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            monitorFieldStep = 0;
            noteConstant(null);
            String boundField = noteAtomicBinding(name);
            String atomicOwner = weaveFieldInstructions
                    ? atomicIntegerOwner(opcode, owner, name, descriptor) : owner;
            String hook = weaveFieldInstructions ? spinLockHook(opcode, atomicOwner, name, descriptor)
                    : null;
            boolean unrelatedTwin = false;
            if (AtomicStoreTaintAnalysis.isJudged(owner, name, descriptor)) {
                boolean derived = atomicStores >= storeVerdicts.size()
                        || storeVerdicts.get(atomicStores);
                atomicStores++;
                // A store whose value was never built from a read cannot lose an update that read
                // would have guarded, so it takes the twin hook that reports it as an update with no
                // read before it instead (#1187). So does an arithmetic update no read of its method
                // decides (#1611). Each store and update form has a twin named by appending
                // "Unrelated" to its hook; TelemetryRegistry defines one for every form listed here.
                if (!derived && hook != null) {
                    unrelatedTwin = true;
                }
            }
            if (hook != null && !atomicOwner.equals(owner)
                    && AtomicStoreTaintAnalysis.isJudged(atomicOwner, name, descriptor)) {
                // The taint analysis counts stores by the instruction's owner, so a store or update
                // through a subclass has no verdict; it takes the twin, which makes no check-then-act
                // claim, and keeps every rule but that one, MISSED_SIGNAL included (#2105 review).
                unrelatedTwin = true;
            }
            String slotHook = weaveFieldInstructions && hook == null
                    ? referenceSlotHook(opcode, owner, name, descriptor) : null;
            boolean messagePassingOffer = weaveFieldInstructions
                    && isMessagePassingQueueCall(opcode, owner, name, descriptor, true);
            boolean messagePassingPoll = weaveFieldInstructions
                    && isMessagePassingQueueCall(opcode, owner, name, descriptor, false);
            // A commons-pool2 return and borrow hand a pooled object to the next borrower through
            // the pool's idle deque, in every mode: a pooled object's accessors are reported
            // without fields=true as well (#1983).
            boolean poolReturn = isPoolCall(opcode, owner, name, descriptor, true);
            boolean poolBorrow = !poolReturn && isPoolCall(opcode, owner, name, descriptor, false);
            boolean poolConfirm = (poolReturn || poolBorrow)
                    && PoolHandOffWeaver.confirmsAtRun(owner, name, descriptor, typePool);
            if (messagePassingOffer) {
                // [queue, element] -> DUP2 -> SWAP -> [queue, element, element, queue]: the offer is
                // published with its container before the queue is asked to accept it (#630, #664),
                // and the call below still sees exactly its own two operands.
                super.visitInsn(Opcodes.DUP2);
                super.visitInsn(Opcodes.SWAP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipOffered",
                        "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
            }
            if (messagePassingPoll) {
                // A copy of the queue waits under the call, for the take below to name it.
                super.visitInsn(Opcodes.DUP);
            }
            if (poolReturn) {
                // [pool, (key,) object] -> ownershipOffered(object, pool) -> as it was: the return
                // is published before the pool can hand the object to anyone else (#1983, #2121).
                PoolHandOffWeaver.offerReturned(getDelegate(), descriptor, poolConfirm);
            }
            if (poolBorrow) {
                // A copy of the pool waits under the call and its wait argument, as for a JCTools
                // poll (#2058).
                PoolHandOffWeaver.copyPoolUnderBorrowArguments(getDelegate(), descriptor);
            }
            if (hook != null) {
                // Same arguments, same result, one static call instead of the virtual one.
                // The twin takes the hook's own descriptor, which is derived from the hook's name.
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY,
                        unrelatedTwin ? hook + "Unrelated" : hook,
                        spinLockHookDescriptor(atomicOwner, hook, descriptor), false);
                dropResultOfVoidCallSite(atomicOwner, hook, descriptor);
            } else if (slotHook != null) {
                // The same substitution for a reference slot (#664): the hook publishes the offer or
                // the take with the slot in hand, and returns what the call returned.
                String slotHookDescriptor = referenceSlotHookDescriptor(owner, slotHook, descriptor);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, slotHook, slotHookDescriptor, false);
                castToCallSiteResult(owner, slotHookDescriptor, descriptor);
            } else {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            }
            if (messagePassingPoll) {
                // [queue, taken] -> DUP_X1 -> SWAP -> [taken, taken, queue] -> call -> [taken].
                super.visitInsn(Opcodes.DUP_X1);
                super.visitInsn(Opcodes.SWAP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipTaken",
                        "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
            } else if (poolBorrow) {
                // The same take, to the confirming hook for an interface-typed call (#2121).
                PoolHandOffWeaver.takeBorrowed(getDelegate(), poolConfirm);
            }
            if (boundField != null && "findVarHandle".equals(name)
                    && descriptor.endsWith(")Ljava/lang/invoke/VarHandle;")) {
                // The handle is on top of the stack: tell the registry which field it reaches, so
                // a spinlock acquired through it can be released by a write to that field (#554).
                super.visitInsn(Opcodes.DUP);
                super.visitLdcInsn(boundField);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "varHandleBound",
                        "(Ljava/lang/Object;Ljava/lang/String;)V", false);
            }
            if (boundField != null && "newUpdater".equals(name)
                    && descriptor.endsWith(")L" + INT_UPDATER + ";")) {
                // The updater counterpart (#558): an updater has no way to name its field, so this
                // is the only place a spinlock taken through it can learn which flag it swaps.
                super.visitInsn(Opcodes.DUP);
                super.visitLdcInsn(boundField);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "atomicUpdaterBound",
                        "(Ljava/lang/Object;Ljava/lang/String;)V", false);
            }
            if (weaveFieldInstructions && slotHook == null
                    && isReferenceTake(opcode, owner, name, descriptor)) {
                // The returned reference is on top of the stack: hand a copy to the registry and
                // leave the original where the caller expects it. Stack-neutral and branch-free.
                super.visitInsn(Opcodes.DUP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipTaken",
                        "(Ljava/lang/Object;)V", false);
            }
            recentConstants.clear();
            if (thisIsUninitialised && opcode == Opcodes.INVOKESPECIAL && "<init>".equals(name)) {
                if (openNewsBeforeSuperCall > 0) {
                    openNewsBeforeSuperCall--;
                } else {
                    thisIsUninitialised = false;
                }
            }
        }

        /**
         * {@return whether a call of {@code AtomicInteger.name(descriptor)} made through a subclass
         * is substituted: a form the table lists that is not {@code intValue} or {@code longValue},
         * the two it lists that a subclass may override (#2105)}
         */
        static boolean substitutedOnSubclasses(String name, String descriptor) {
            return !"intValue".equals(name) && !"longValue".equals(name)
                    && atomicHook(ATOMIC_INTEGER_FORMS, name, descriptor, "") != null;
        }

        /** {@link #substitutedOnSubclasses} for a class that extends {@code AtomicLong} (#2105). */
        static boolean substitutedOnLongSubclasses(String name, String descriptor) {
            return !"intValue".equals(name) && !"longValue".equals(name)
                    && atomicHook(ATOMIC_LONG_FORMS, name, descriptor, "") != null;
        }

        /**
         * {@return the registry hook that replaces this call, or {@code null}}
         *
         * <p>A compare-and-swap on an {@code int} flag is how a spinlock is taken and released,
         * and the stores are how it is released too (#554). Four shapes reach one:
         * <ul>
         *   <li>a {@code VarHandle} on an {@code int} instance field. Only one object coordinate and
         *       an {@code int} qualify: a static field has no receiver to own the lock, and an array
         *       element is not a flag field. The descriptor is the call site's own, since
         *       {@code VarHandle} methods are signature-polymorphic;</li>
         *   <li>an {@code AtomicIntegerFieldUpdater}: {@code compareAndSet}, {@code set},
         *       {@code lazySet} (#558);</li>
         *   <li>an {@code AtomicBoolean} used as the lock: {@code compareAndSet},
         *       {@code getAndSet}, {@code set}, {@code lazySet} (#558);</li>
         *   <li>an {@code AtomicInteger} used as the lock: {@code compareAndSet}, {@code set},
         *       {@code lazySet} (#558).</li>
         * </ul>
         * The value-returning releases are substituted too (#658, #667), because a release the
         * weaver does not see leaves a window re-confirmation cannot close (see {@code SpinLocks}):
         * on the handle every {@code getAnd} form ({@code getAndSet}, {@code getAndAdd} and the
         * {@code getAndBitwise} forms, each with its {@code Acquire} and {@code Release} variant),
         * every {@code compareAndExchange} (all with an {@code int} or void call-site result) and
         * every weak swap; on the atomics and the updater the forms their tables list, which
         * include {@code setPlain}, {@code setOpaque}, {@code setRelease}, the update and
         * accumulate forms and the deprecated {@code weakCompareAndSet}. Every hook consumes exactly
         * the stack the original call did and returns what it returned. A release through any other
         * call is not substituted; the registry re-confirms a hold against the flag instead of
         * relying on seeing it, and {@code SpinLocks} lists those forms.
         *
         * <p>{@code AtomicInteger.get}, its increments and the {@code AtomicLong} calls are here for
         * a get followed by a set (#1157) or by an arithmetic update (#1249), not for locking: the
         * same substitution, the same stack, a different reader. {@code AtomicBoolean.get} is
         * here for the happens-before model alone (#1315): the acquire of the store whose value
         * it returned, which is what orders a reader after a completion flag's writer.
         */
        private static @Nullable String spinLockHook(int opcode, String owner, String name,
                                                     String descriptor) {
            if (opcode != Opcodes.INVOKEVIRTUAL) {
                return null;
            }
            return switch (owner) {
                case VAR_HANDLE -> varHandleHook(name, descriptor);
                case INT_UPDATER -> atomicHook(INT_UPDATER_FORMS, name, descriptor, "IntUpdater");
                case LONG_UPDATER -> atomicHook(LONG_UPDATER_FORMS, name, descriptor, "LongUpdater");
                case ATOMIC_INTEGER_ARRAY -> atomicHook(ATOMIC_INTEGER_ARRAY_FORMS, name, descriptor, "AtomicIntegerArray");
                case ATOMIC_LONG_ARRAY -> atomicHook(ATOMIC_LONG_ARRAY_FORMS, name, descriptor, "AtomicLongArray");
                case ATOMIC_BOOLEAN -> atomicHook(ATOMIC_BOOLEAN_FORMS, name, descriptor, "AtomicBoolean");
                case ATOMIC_INTEGER -> atomicHook(ATOMIC_INTEGER_FORMS, name, descriptor, "AtomicInteger");
                case ATOMIC_LONG -> atomicHook(ATOMIC_LONG_FORMS, name, descriptor, "AtomicLong");
                default -> null;
            };
        }

        /**
         * {@return {@code name + suffix}, the registry hook for this atomic call, when its descriptor
         * is the one {@code forms} lists for {@code name}, else {@code null}}
         *
         * <p>Every hook on an atomic is named for the method it replaces and the type it replaces it
         * on, so the tables below hold only the exact descriptor each form is matched on. An exact
         * match is what makes the substitution stack-neutral: the hook takes the receiver and then
         * exactly these parameters, and returns exactly this result.
         */
        private static @Nullable String atomicHook(Map<String, String> forms, String name,
                                                   String descriptor, String suffix) {
            return descriptor.equals(forms.get(name)) ? name + suffix : null;
        }

        /** {@return the {@code VarHandle} hook for an {@code int} instance-field call, or {@code null}} */
        private static @Nullable String varHandleHook(String name, String descriptor) {
            if (!descriptor.startsWith("(L")) {
                return null;
            }
            int firstSemicolon = descriptor.indexOf(';');
            String tail = descriptor.substring(firstSemicolon + 1);
            // compareAndSet and the weak swaps are declared boolean, so their descriptor is fixed.
            // The getAnd forms and compareAndExchange are declared Object: the call site says
            // (int) when the result is used and void when it is a statement (#658); any other
            // result type is left alone.
            boolean intOrVoid = tail.endsWith(")I") || tail.endsWith(")V");
            String intHook = switch (name) {
                case "compareAndSet", "weakCompareAndSet", "weakCompareAndSetPlain",
                     "weakCompareAndSetAcquire", "weakCompareAndSetRelease" ->
                        "II)Z".equals(tail) ? name + "Int" : null;
                case "compareAndExchange", "compareAndExchangeAcquire", "compareAndExchangeRelease" ->
                        tail.startsWith("II)") && intOrVoid ? name + "Int" : null;
                case "getAndSet", "getAndSetAcquire", "getAndSetRelease",
                     "getAndAdd", "getAndAddAcquire", "getAndAddRelease",
                     "getAndBitwiseOr", "getAndBitwiseOrAcquire", "getAndBitwiseOrRelease",
                     "getAndBitwiseAnd", "getAndBitwiseAndAcquire", "getAndBitwiseAndRelease",
                     "getAndBitwiseXor", "getAndBitwiseXorAcquire", "getAndBitwiseXorRelease" ->
                        tail.startsWith("I)") && intOrVoid ? name + "Int" : null;
                case "set", "setVolatile", "setRelease", "setOpaque" ->
                        "I)V".equals(tail) ? name + "Int" : null;
                // The acquiring reads, for publication and the check of a check-then-act (#1275, #1317).
                case "getVolatile", "getAcquire" -> ")I".equals(tail) ? name + "Int" : null;
                default -> null;
            };
            if (intHook != null) {
                return intHook;
            }
            // The same forms on a long field, for publication and check-then-act only: a long is
            // never a spinlock flag (#1275, #1317).
            boolean longOrVoid = tail.endsWith(")J") || tail.endsWith(")V");
            return switch (name) {
                case "compareAndSet", "weakCompareAndSet", "weakCompareAndSetPlain",
                     "weakCompareAndSetAcquire", "weakCompareAndSetRelease" ->
                        "JJ)Z".equals(tail) ? name + "Long" : null;
                case "compareAndExchange", "compareAndExchangeAcquire", "compareAndExchangeRelease" ->
                        tail.startsWith("JJ)") && longOrVoid ? name + "Long" : null;
                case "getAndSet", "getAndSetAcquire", "getAndSetRelease",
                     "getAndAdd", "getAndAddAcquire", "getAndAddRelease",
                     "getAndBitwiseOr", "getAndBitwiseOrAcquire", "getAndBitwiseOrRelease",
                     "getAndBitwiseAnd", "getAndBitwiseAndAcquire", "getAndBitwiseAndRelease",
                     "getAndBitwiseXor", "getAndBitwiseXorAcquire", "getAndBitwiseXorRelease" ->
                        tail.startsWith("J)") && longOrVoid ? name + "Long" : null;
                case "set", "setVolatile", "setRelease", "setOpaque" ->
                        "J)V".equals(tail) ? name + "Long" : null;
                case "getVolatile", "getAcquire" -> ")J".equals(tail) ? name + "Long" : null;
                default -> null;
            };
        }

        /**
         * {@return the static descriptor of {@code hook}: the virtual call's own, with the receiver
         * it was invoked on as the first parameter}
         *
         * <p>A {@code VarHandle} call site declares whatever types it pushed, so its hooks take the
         * erased {@code Object} receiver and {@code int} values the registry declares instead.
         */
        private static String spinLockHookDescriptor(String owner, String hook, String descriptor) {
            if (VAR_HANDLE.equals(owner) && hook.endsWith("Long")) {
                String prefix = "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;";
                if ("getVolatileLong".equals(hook) || "getAcquireLong".equals(hook)) {
                    return prefix + ")J";
                }
                if (hook.startsWith("compareAndSet") || hook.startsWith("weakCompareAndSet")) {
                    return prefix + "JJ)Z";
                }
                if (hook.startsWith("compareAndExchange")) {
                    return prefix + "JJ)J";
                }
                if (hook.startsWith("getAnd")) {
                    return prefix + "J)J";
                }
                return prefix + "J)V";
            }
            if (VAR_HANDLE.equals(owner)) {
                if ("getVolatileInt".equals(hook) || "getAcquireInt".equals(hook)) {
                    return "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;)I";
                }
                if (hook.startsWith("compareAndSet") || hook.startsWith("weakCompareAndSet")) {
                    return "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;II)Z";
                }
                if (hook.startsWith("compareAndExchange")) {
                    return "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;II)I";
                }
                if (hook.startsWith("getAnd")) {
                    return "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;I)I";
                }
                return "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;I)V";
            }
            return "(L" + owner + ";" + descriptor.substring(1);
        }
        /**
         * Pops the value a {@code VarHandle} hook returns when its call site declared no result.
         *
         * <p>{@code getAndSet}, {@code getAndAdd} and {@code compareAndExchange} are declared to
         * return {@code Object}, so a call used as a statement compiles with a {@code void}
         * descriptor, while the hook that replaces it returns the {@code int} or {@code long}. One
         * {@code POP} for an {@code int} or {@code boolean}, one {@code POP2} for a {@code long},
         * which takes two stack slots, leaves the stack exactly as the void call would have:
         * stack-neutral and branch-free (#658). A {@code POP} of a {@code long} left half of it on the
         * stack, and the class failed verification as it loaded (#1494).
         */
        private void dropResultOfVoidCallSite(String owner, String hook, String descriptor) {
            if (!descriptor.endsWith(")V")) {
                return;
            }
            String hookDescriptor = spinLockHookDescriptor(owner, hook, descriptor);
            if (hookDescriptor.endsWith(")J") || hookDescriptor.endsWith(")D")) {
                super.visitInsn(Opcodes.POP2);
            } else if (!hookDescriptor.endsWith(")V")) {
                super.visitInsn(Opcodes.POP);
            }
        }

        /**
         * {@return the registry hook that replaces this reference-slot call, or {@code null}}
         *
         * <p>A reference slot is a container of one, and netty moves a chunk between magazines
         * through one (#555): stored with {@code set}, {@code lazySet} or a compare-and-set, and
         * taken with {@code getAndSet}. Substituting both ends puts the slot in the registry's hand
         * at each, so a take-first generation can be matched to the offer that filled the slot
         * (#664, #692). An {@code AtomicReference} {@code get} or {@code getAcquire} is substituted
         * as well, so a read that returned what a store published acquires it (#741). The atomic
         * calls are matched on their exact erased descriptors. A
         * {@code VarHandle} call qualifies on an instance field, a static field, or an array
         * element, with each operand a reference except the array element index.
         */
        private static @Nullable String referenceSlotHook(int opcode, String owner, String name,
                                                          String descriptor) {
            if (opcode != Opcodes.INVOKEVIRTUAL) {
                return null;
            }
            return switch (owner) {
                case ATOMIC_REFERENCE -> atomicHook(ATOMIC_REFERENCE_FORMS, name, descriptor,
                        "AtomicReference");
                case REFERENCE_UPDATER -> atomicHook(REFERENCE_UPDATER_FORMS, name, descriptor,
                        "ReferenceUpdater");
                case REFERENCE_ARRAY -> atomicHook(REFERENCE_ARRAY_FORMS, name, descriptor,
                        "ReferenceArray");
                case STAMPED_REFERENCE -> atomicHook(STAMPED_REFERENCE_FORMS, name, descriptor,
                        "StampedReference");
                case MARKABLE_REFERENCE -> atomicHook(MARKABLE_REFERENCE_FORMS, name, descriptor,
                        "MarkableReference");
                case VAR_HANDLE -> referenceHandleHook(name, descriptor);
                default -> null;
            };
        }

        /** {@return the {@code VarHandle} hook for a reference slot call, or {@code null}} */
        private static @Nullable String referenceHandleHook(String name, String descriptor) {
            Type[] arguments = Type.getArgumentTypes(descriptor);
            Type result = Type.getReturnType(descriptor);
            if (arguments.length >= 2 && isReference(arguments[0]) && arguments[1].getSort() == Type.INT) {
                for (int i = 2; i < arguments.length; i++) {
                    if (!isReference(arguments[i])) {
                        return null;
                    }
                }
                boolean matches = switch (name) {
                    case "set", "setVolatile", "setRelease", "setOpaque" ->
                            arguments.length == 3 && result.getSort() == Type.VOID;
                    case "compareAndSet" -> arguments.length == 4 && result.getSort() == Type.BOOLEAN;
                    case "getAndSet" -> arguments.length == 3 && isReferenceOrIgnored(result);
                    // The acquiring reads (#741); a plain or opaque get orders nothing.
                    case "getVolatile", "getAcquire" -> arguments.length == 2 && isReference(result);
                    // The exchanges and weak swaps, both sides or one (#1336); the plain one orders nothing.
                    case "compareAndExchange", "compareAndExchangeAcquire", "compareAndExchangeRelease" ->
                            arguments.length == 4 && isReferenceOrIgnored(result);
                    case "weakCompareAndSet", "weakCompareAndSetAcquire", "weakCompareAndSetRelease" ->
                            arguments.length == 4 && result.getSort() == Type.BOOLEAN;
                    default -> false;
                };
                return matches ? name + "ArrayReferenceHandle" : null;
            }

            for (Type argument : arguments) {
                if (!isReference(argument)) {
                    return null;
                }
            }
            boolean instanceMatches = switch (name) {
                case "set", "setVolatile", "setRelease", "setOpaque" ->
                        arguments.length == 2 && result.getSort() == Type.VOID;
                case "compareAndSet" -> arguments.length == 3 && result.getSort() == Type.BOOLEAN;
                case "getAndSet" -> arguments.length == 2 && isReferenceOrIgnored(result);
                case "getVolatile", "getAcquire" -> arguments.length == 1 && isReference(result);
                case "compareAndExchange", "compareAndExchangeAcquire", "compareAndExchangeRelease" ->
                        arguments.length == 3 && isReferenceOrIgnored(result);
                case "weakCompareAndSet", "weakCompareAndSetAcquire", "weakCompareAndSetRelease" ->
                        arguments.length == 3 && result.getSort() == Type.BOOLEAN;
                default -> false;
            };
            if (instanceMatches) {
                return name + "ReferenceHandle";
            }
            boolean staticMatches = switch (name) {
                case "set", "setVolatile", "setRelease", "setOpaque" ->
                        arguments.length == 1 && result.getSort() == Type.VOID;
                case "compareAndSet" -> arguments.length == 2 && result.getSort() == Type.BOOLEAN;
                case "getAndSet" -> arguments.length == 1 && isReferenceOrIgnored(result);
                case "getVolatile", "getAcquire" -> arguments.length == 0 && isReference(result);
                case "compareAndExchange", "compareAndExchangeAcquire", "compareAndExchangeRelease" ->
                        arguments.length == 2 && isReferenceOrIgnored(result);
                case "weakCompareAndSet", "weakCompareAndSetAcquire", "weakCompareAndSetRelease" ->
                        arguments.length == 2 && result.getSort() == Type.BOOLEAN;
                default -> false;
            };
            return staticMatches ? name + "StaticReferenceHandle" : null;
        }

        private static boolean isReference(Type type) {
            return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
        }

        /**
         * {@return whether a {@code VarHandle} call that answers with a reference declares {@code result}} One used as
         * a statement declares none, and stores what it stores all the same.
         */
        private static boolean isReferenceOrIgnored(Type result) {
            return isReference(result) || result.getSort() == Type.VOID;
        }

        /**
         * {@return the static descriptor of a reference-slot hook}
         *
         * <p>An atomic's hook takes the atomic and then the call's own erased parameters. A
         * {@code VarHandle} hook takes the handle and one {@code Object} per operand (plus the
         * {@code int} index for an array element), and returns {@code Object} for a
         * {@code getAndSet}, an acquiring read or a {@code compareAndExchange} (#1336), which
         * {@link #castToCallSiteResult} narrows back.
         */
        private static String referenceSlotHookDescriptor(String owner, String hook,
                                                          String descriptor) {
            if (!VAR_HANDLE.equals(owner)) {
                return "(L" + owner + ";" + descriptor.substring(1);
            }
            String result = hook.startsWith("get") || hook.startsWith("compareAndExchange")
                    ? "Ljava/lang/Object;"
                    : hook.startsWith("compareAndSet") || hook.startsWith("weakCompareAndSet") ? "Z" : "V";
            if (hook.endsWith("ArrayReferenceHandle")) {
                return "(Ljava/lang/invoke/VarHandle;Ljava/lang/Object;I"
                        + "Ljava/lang/Object;".repeat(Type.getArgumentTypes(descriptor).length - 2)
                        + ")" + result;
            }
            return "(Ljava/lang/invoke/VarHandle;"
                    + "Ljava/lang/Object;".repeat(Type.getArgumentTypes(descriptor).length)
                    + ")" + result;
        }

        /**
         * Casts a {@code VarHandle} reference hook's {@code Object} result to the type the call
         * site declared, or pops it where the site declared none, as
         * {@link #dropResultOfVoidCallSite} does for a number.
         *
         * <p>A signature-polymorphic call site is verified against its own declared result, and no
         * cast follows it in the bytecode, so the substituted {@code Object} must be narrowed where
         * the call was. The handle's own invocation makes the same checked conversion, so the cast
         * fails exactly when the original call would have. {@code CHECKCAST} is stack-neutral and
         * branch-free, adds a constant-pool entry and no member, and resolves its class when it
         * runs, never inside the agent. An atomic's hook already returns what the call returned.
         */
        private void castToCallSiteResult(String owner, String hookDescriptor, String descriptor) {
            if (!VAR_HANDLE.equals(owner)) {
                return;
            }
            Type result = Type.getReturnType(descriptor);
            if (result.getSort() == Type.VOID) {
                if (hookDescriptor.endsWith(")Ljava/lang/Object;")) {
                    super.visitInsn(Opcodes.POP);
                }
            } else if (isReference(result) && !"java/lang/Object".equals(result.getInternalName())) {
                super.visitTypeInsn(Opcodes.CHECKCAST, result.getInternalName());
            }
        }

        /**
         * {@return whether this is an offer ({@code offering}) or a poll on JCTools'
         * {@code MessagePassingQueue}}
         *
         * <p>JCTools' lock-free queue interface, which netty and others shade under their own
         * package, so it is recognised by the tail of its name. netty's buffer recycler hands a
         * pooled buffer to the next thread through it. Only calls typed by the interface match,
         * with {@code offer}/{@code relaxedOffer} taking one element and {@code poll}/
         * {@code relaxedPoll} returning one, which is the erased shape of every JCTools queue.
         */
        private static boolean isMessagePassingQueueCall(int opcode, String owner, String name,
                                                         String descriptor, boolean offering) {
            if (opcode != Opcodes.INVOKEINTERFACE
                    || !owner.endsWith("jctools/queues/MessagePassingQueue")) {
                return false;
            }
            return offering
                    ? ("offer".equals(name) || "relaxedOffer".equals(name))
                            && "(Ljava/lang/Object;)Z".equals(descriptor)
                    : ("poll".equals(name) || "relaxedPoll".equals(name))
                            && "()Ljava/lang/Object;".equals(descriptor);
        }

        /**
         * {@return whether this is a commons-pool2 hand-off call, a subclass owner resolved through
         * the type pool (#2121); see {@link PoolHandOffWeaver#isPoolCall}}
         */
        private boolean isPoolCall(int opcode, String owner, String name,
                                   String descriptor, boolean returning) {
            return PoolHandOffWeaver.isPoolCall(opcode, owner, name, descriptor, returning, typePool);
        }

        /**
         * {@return whether this call swaps a reference out of a {@code VarHandle} slot the
         * substitution above does not cover}
         *
         * <p>{@code getAndSet} returns the value it replaced, and that value is no longer in the
         * slot, so the slot hands it to this thread and to no other (#555). The atomic slots and a
         * {@code VarHandle} on an instance field, a static field, or an array element are substituted
         * and report the take with their container (#664, #692); what is left is any {@code getAndSet}
         * the substitution does not cover, where the take is still reported, without a container. A
         * {@code VarHandle} call is signature-polymorphic, so its descriptor is whatever the call site
         * declared; the return type is what decides.
         */
        private static boolean isReferenceTake(int opcode, String owner, String name,
                                                String descriptor) {
            return opcode == Opcodes.INVOKEVIRTUAL && "getAndSet".equals(name)
                    && VAR_HANDLE.equals(owner) && isReference(Type.getReturnType(descriptor));
        }
        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            noteConstant(null);
            if (opcode == Opcodes.ALOAD && !(thisIsUninitialised && varIndex == 0)) {
                monitorFieldStep = 1;
                monitorOwnerLocal = varIndex;
            } else if (opcode == Opcodes.ASTORE && monitorFieldStep == 3 && varIndex != monitorOwnerLocal) {
                monitorFieldStep = 4;
            } else {
                monitorFieldStep = 0;
            }
            super.visitVarInsn(opcode, varIndex);
        }

        // The remaining visits can sit between two instructions of the monitor-field shape, so
        // each ends a match before delegating (#793).

        @Override
        public void visitLabel(Label label) {
            monitorFieldStep = 0;
            noteConstant(null);
            meetFactsAt(label);
            super.visitLabel(label);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            monitorFieldStep = 0;
            noteConstant(null);
            carryFactsTo(label);
            if (opcode == Opcodes.GOTO) {
                fallsThrough = false;
            }
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            monitorFieldStep = 0;
            noteConstant(null);
            if (thisIsUninitialised && opcode == Opcodes.NEW) {
                openNewsBeforeSuperCall++;
            }
            super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            monitorFieldStep = 0;
            noteConstant(null);
            super.visitIincInsn(varIndex, increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt,
                                         Label... labels) {
            monitorFieldStep = 0;
            noteConstant(null);
            carryFactsTo(dflt);
            for (Label target : labels) {
                carryFactsTo(target);
            }
            fallsThrough = false;
            super.visitTableSwitchInsn(min, max, dflt, labels);
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys,
                                          Label[] labels) {
            monitorFieldStep = 0;
            noteConstant(null);
            carryFactsTo(dflt);
            for (Label target : labels) {
                carryFactsTo(target);
            }
            fallsThrough = false;
            super.visitLookupSwitchInsn(dflt, keys, labels);
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            monitorFieldStep = 0;
            noteConstant(null);
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor,
                                           Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            monitorFieldStep = 0;
            noteConstant(null);
            Handle hook = weaveFieldInstructions
                    ? atomicReferenceHook(bootstrapMethodHandle, bootstrapMethodArguments) : null;
            if (hook == null) {
                super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle,
                        bootstrapMethodArguments);
                return;
            }
            Object[] redirected = bootstrapMethodArguments.clone();
            redirected[1] = hook;
            super.visitInvokeDynamicInsn(name, CollectionAccessWeaver.capturingReceiverAs(descriptor,
                            Type.getArgumentTypes(hook.getDesc())[0].getInternalName()),
                    bootstrapMethodHandle, redirected);
        }

        /**
         * {@return the hook that a method reference to an atomic, such as {@code flag::get}, is pointed at, or
         * {@code null} when this {@code invokedynamic} is left alone}
         *
         * <p>The JVM makes such a call from a hidden class it spins at link time, which no agent weaves, so a flag
         * polled through a {@code BooleanSupplier} published nothing and the poller came after nobody.
         * {@link CollectionAccessWeaver#replaceableImplementation} says which bootstraps may be changed, and why
         * so few. A {@code VarHandle} is never the receiver: its methods take the call site's own types, and a
         * reference to one has none.
         *
         * <p>A store or an update made this way takes the hook's {@code Unrelated} twin, as one through a subclass
         * does: what it stores comes from whoever calls the reference, which this method does not show.
         */
        private @Nullable Handle atomicReferenceHook(Handle bootstrap, Object[] arguments) {
            Handle call = CollectionAccessWeaver.replaceableImplementation(bootstrap, arguments);
            if (call == null || call.getTag() != Opcodes.H_INVOKEVIRTUAL || VAR_HANDLE.equals(call.getOwner())) {
                return null;
            }
            String name = call.getName();
            String descriptor = call.getDesc();
            String owner = atomicIntegerOwner(Opcodes.INVOKEVIRTUAL, call.getOwner(), name, descriptor);
            String hook = spinLockHook(Opcodes.INVOKEVIRTUAL, owner, name, descriptor);
            if (hook != null) {
                return new Handle(Opcodes.H_INVOKESTATIC, REGISTRY,
                        AtomicStoreTaintAnalysis.isJudged(owner, name, descriptor) ? hook + "Unrelated" : hook,
                        spinLockHookDescriptor(owner, hook, descriptor), false);
            }
            hook = referenceSlotHook(Opcodes.INVOKEVIRTUAL, owner, name, descriptor);
            return hook == null ? null : new Handle(Opcodes.H_INVOKESTATIC, REGISTRY, hook,
                    referenceSlotHookDescriptor(owner, hook, descriptor), false);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object @Nullable [] local, int numStack,
                               Object @Nullable [] stack) {
            monitorFieldStep = 0;
            super.visitFrame(type, numLocal, local, numStack, stack);
        }


        /**
         * Leaves the receiver and, for a reference store, the value being stored on top.
         *
         * <p>Which instance a field belongs to is the difference between six threads racing on one
         * object and six threads each using their own. Without it a per-call object, a hasher, a
         * matcher, an iterator, aggregates by field name and reads as shared, which is a false
         * positive on code that is not even concurrent.
         *
         * <p>The stored value answers a different question (#326). An access stream that carries
         * no values cannot tell an idempotent value apart from a side effect, so a double-submit
         * shaped like a view cache converges on the field exactly like a cache and is excused for
         * it. An instance reference store is the shape where the value is already on the stack in
         * the right place - {@code DUP2} leaves receiver and value in argument order with nothing
         * to undo - so it costs two instructions and no scratch slot. A primitive or category-2
         * store passes {@code null} here, and the analysis reads that as "not known" rather than
         * as evidence. The static reference store reaches its value too, one instruction further
         * along; see {@link #liftStaticReceiver}.
         *
         * <p>Done with stack manipulation rather than a scratch local on purpose: a local would
         * grow {@code maxLocals} and put a write and a read of an undeclared slot into a method
         * whose stack map frames the weaver deliberately does not recompute. Every sequence here is
         * branch-free and returns the stack to the exact shape the field instruction expects, so
         * only {@code maxStack} moves, which is what {@code COMPUTE_MAXS} is for.
         */
        private void liftReceiver(boolean isWrite, String descriptor) {
            if (!isWrite) {
                super.visitInsn(Opcodes.DUP);                 // obj -> obj, obj
                super.visitInsn(Opcodes.ACONST_NULL);         //     -> obj, obj, null
            } else if (isCategoryTwo(descriptor)) {
                super.visitInsn(Opcodes.DUP2_X1);             // obj, v1, v2 -> v1, v2, obj, v1, v2
                super.visitInsn(Opcodes.POP2);                //             -> v1, v2, obj
                super.visitInsn(Opcodes.DUP);                 //             -> v1, v2, obj, obj
                super.visitInsn(Opcodes.ACONST_NULL);         //             -> ..., obj, obj, null
            } else if (isReference(descriptor)) {
                // The value is already where the hook wants it: DUP2 leaves (receiver, stored)
                // in argument order, and the field instruction's own operands are untouched
                // beneath, so unlike every other write shape this one needs no restore.
                super.visitInsn(Opcodes.DUP2);                // obj, v -> obj, v, obj, v
            } else {
                super.visitInsn(Opcodes.DUP2);                // obj, v -> obj, v, obj, v
                super.visitInsn(Opcodes.POP);                 //        -> obj, v, obj
                super.visitInsn(Opcodes.ACONST_NULL);         //        -> obj, v, obj, null
            }
        }

        /**
         * Leaves the declaring class and, for a reference store, the value being stored on top.
         *
         * <p>The static counterpart of {@link #liftReceiver}. There is no receiver to lift: the
         * declaring class stands in for it, its identity stays 0 on the hook side exactly as
         * before, and its monitor is what a static {@code synchronized} method somewhere up the
         * stack would be holding.
         *
         * <p>The value is the part that used to be given up (#337). A static store has only the
         * value on the stack, with the class constant pushed above it, so unlike {@code PUTFIELD}
         * the two are in the wrong order and {@code DUP2} cannot fix it. {@code DUP; class; SWAP}
         * can: it copies the value, pushes the class above the copy, and exchanges the top two,
         * leaving the original value untouched at the bottom for the {@code PUTSTATIC} that
         * follows. Both exchanged operands are references, so they are category 1 and
         * {@code SWAP} is legal on them; without that guarantee the instruction would be
         * rejected by the verifier, which is why only reference descriptors take this path.
         *
         * <p>Everything else keeps passing {@code null}: a primitive store's value is not an
         * object to identify, a category-2 store cannot be swapped at all, and a
         * {@code GETSTATIC} has no value on the stack yet. The analysis reads {@code null} as
         * "not known" rather than as evidence, so those shapes keep the answer they had.
         */
        private void liftStaticReceiver(String owner, boolean isWrite, String descriptor) {
            boolean liftValue = isWrite && isReference(descriptor);
            if (liftValue) {
                super.visitInsn(Opcodes.DUP);                 // v -> v, v
            }
            if (classConstantsUsable) {
                super.visitLdcInsn(Type.getObjectType(owner));
            } else {
                super.visitInsn(Opcodes.ACONST_NULL);
            }
            if (liftValue) {
                super.visitInsn(Opcodes.SWAP);                // v, v, class -> v, class, v
            } else {
                super.visitInsn(Opcodes.ACONST_NULL);
            }
        }

        /**
         * Puts the receiver back underneath a two-slot value after the recording call.
         *
         * <p>Only the category-2 write needs it: lifting the receiver out from under a {@code long}
         * or {@code double} is the one case that cannot be undone by duplication alone.
         */
        private void restoreReceiverBelowValue(String descriptor) {
            if (isCategoryTwo(descriptor)) {
                super.visitInsn(Opcodes.DUP_X2);              // v1, v2, obj -> obj, v1, v2, obj
                super.visitInsn(Opcodes.POP);                 //             -> obj, v1, v2
            }
        }

        private static boolean isCategoryTwo(String descriptor) {
            return "J".equals(descriptor) || "D".equals(descriptor);
        }

        /** {@return whether {@code descriptor} names a reference type, so its value is an Object} */
        private static boolean isReference(String descriptor) {
            return descriptor.charAt(0) == 'L' || descriptor.charAt(0) == '[';
        }


        /**
         * Tracks the "write it, then publish it with a volatile write" idiom inside one method.
         *
         * <p>Guava's memoizing supplier is the canonical case: it assigns {@code value} under its
         * own monitor and then assigns the <em>volatile</em> {@code delegate}, and every reader
         * reads {@code delegate} before {@code value}. The plain field is safely published by that
         * ordering, and reporting it means telling the author of correct code to fix it.
         *
         * <p>Both halves are visible here, in program order, which is what makes the rule checkable
         * rather than assumed: a volatile write publishes the plain writes this method made before
         * it on a path that reaches it, to any object, since the write orders all of them (a node's
         * fields published by a volatile tail is the same idiom), and a plain read only counts as
         * ordered when this method has already read a volatile field of that owner on every path
         * to it (#1416). A class that writes the plain field and never
         * publishes it, or reads it without reading the volatile guard first, is untouched by this
         * and keeps its finding.
         */
        private void notePublication(String owner, String name, boolean isWrite, boolean isVolatile) {
            String identifier = identifier(declaringOwner(owner, name), name);
            if (isVolatile) {
                if (isWrite) {
                    for (String published : plainWritesInThisMethod) {
                        super.visitLdcInsn(published);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "publishedByVolatile",
                                "(Ljava/lang/String;)V", false);
                    }
                    plainWritesInThisMethod.clear();
                } else {
                    ownersWithVolatileReadInThisMethod.add(owner);
                }
            } else if (isWrite) {
                plainWritesInThisMethod.add(identifier);
            }
        }

        private void noteConstant(@Nullable Integer constant) {
            pendingConstant = constant;
        }

        /** The publication facts as a jump leaves them for its target. */
        private record FlowFacts(List<String> plainWrites, Set<String> volatileReadOwners) {
        }

        /** Records the facts the current path carries to {@code target}, met with any already there. */
        private void carryFactsTo(Label target) {
            if (!fallsThrough || visitedLabels.contains(target)) {
                return;
            }
            FlowFacts here = new FlowFacts(new java.util.ArrayList<>(plainWritesInThisMethod),
                    new java.util.HashSet<>(ownersWithVolatileReadInThisMethod));
            factsAtTarget.merge(target, here, (a, b) -> {
                for (String write : b.plainWrites()) {
                    if (!a.plainWrites().contains(write)) {
                        a.plainWrites().add(write);
                    }
                }
                a.volatileReadOwners().retainAll(b.volatileReadOwners());
                return a;
            });
        }

        /**
         * Sets the facts at {@code label} to the meet of the paths reaching it: the fall-through,
         * when the instruction before can run on, and every forward jump seen. A label no path
         * reaches yet, an exception handler or a loop head entered only by a jump back, starts
         * with nothing known.
         */
        private void meetFactsAt(Label label) {
            visitedLabels.add(label);
            FlowFacts jumpedIn = factsAtTarget.remove(label);
            if (!fallsThrough) {
                plainWritesInThisMethod.clear();
                ownersWithVolatileReadInThisMethod.clear();
                if (jumpedIn != null) {
                    plainWritesInThisMethod.addAll(jumpedIn.plainWrites());
                    ownersWithVolatileReadInThisMethod.addAll(jumpedIn.volatileReadOwners());
                }
            } else if (jumpedIn != null) {
                for (String write : jumpedIn.plainWrites()) {
                    if (!plainWritesInThisMethod.contains(write)) {
                        plainWritesInThisMethod.add(write);
                    }
                }
                ownersWithVolatileReadInThisMethod.retainAll(jumpedIn.volatileReadOwners());
            }
            fallsThrough = true;
        }

        /**
         * {@return the tag describing what this write puts in the field}
         *
         * <p>{@link #NOT_A_CONSTANT_WRITE} unless the value came from a constant instruction and
         * this method has not read the field, in which case the constant itself is the tag.
         */
        private int constantTag(boolean isWrite, String identifier) {
            if (!isWrite || pendingConstant == null || pendingConstant == SINGLE_CHECK_CACHE
                    || fieldsReadInThisMethod.contains(identifier)) {
                return NOT_A_CONSTANT_WRITE;
            }
            return pendingConstant;
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            String declaring = declaringOwner(owner, name);
            String identifier = identifier(declaring, name);
            if (opcode == Opcodes.GETFIELD && monitorFieldStep == 1 && isReference(descriptor)) {
                monitorFieldStep = 2;
                monitorFieldKey = MonitorFieldWeaver.fieldKey(declaring, name);
            } else {
                monitorFieldStep = 0;
            }
            boolean write = opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC;
            if (FlagTakeAnalysis.isFlagStore(opcode, descriptor)) {
                flagStores++;
            }
            int tag = constantTag(write, identifier);
            if (!write) {
                fieldsReadInThisMethod.add(identifier);
            }
            boolean isStaticAccess = opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
            // The class a static field's hooks name; an instance field's hooks take its receiver.
            String hookOwner = isStaticAccess ? staticOwner(owner, name) : owner;
            // An instance field touched before the super constructor has run belongs to an object
            // that cannot have escaped yet: no other thread can hold a reference to something still
            // being constructed, so there is nothing to observe. Recording it anyway would be worse
            // than useless, because the verifier forbids passing uninitializedThis to
            // identityHashCode, so the access would land in the identity-0 bucket and merge with
            // every other instance. javac writes captured fields there in every inner class.
            boolean constructionWrite = write && !isStaticAccess && insideConstructor;
            boolean volatileLoad = false;
            boolean guardedLoad = false;
            if (weaveFieldInstructions && shouldWeave(owner) && !constructionWrite
                    && (isStaticAccess || !thisIsUninitialised)) {
                boolean isWrite = write;
                boolean isStatic = isStaticAccess;
                boolean isVolatile = isVolatile(owner, name);
                boolean cached = !isStatic && singleCheckCaches.contains(name)
                        && owner.equals(classInternalName);
                if (isStatic) {
                    liftStaticReceiver(hookOwner, isWrite, descriptor);
                } else if (cached && isWrite) {
                    super.visitInsn(Opcodes.DUP2);            // obj, v -> obj, v, obj, v
                } else {
                    liftReceiver(isWrite, descriptor);
                }
                pushMethodMonitor();
                super.visitMethodInsn(Opcodes.INVOKESTATIC, THREAD, "currentThread",
                        "()Ljava/lang/Thread;", false);
                super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, THREAD, "threadId", "()J", false);
                super.visitLdcInsn(identifier);
                super.visitInsn(isWrite ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                super.visitInsn(isVolatile ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                super.visitLdcInsn(cached ? SINGLE_CHECK_CACHE : tag);
                super.visitInsn(ownersWithVolatileReadInThisMethod.contains(owner)
                        ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                super.visitInsn(isStatic ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "recordAccess",
                        "(Ljava/lang/Object;" + (cached && isWrite ? "I" : "Ljava/lang/Object;")
                                + "Ljava/lang/Object;JLjava/lang/String;ZZIZZ)V", false);
                if (isWrite && !isStatic) {
                    restoreReceiverBelowValue(descriptor);
                }
                // A plain reference load: the acquire half of a guarded hand-off (#1247). In every
                // method, not only where a lock shows, since a helper of another class may run
                // under its caller's monitor (#1754); under no lock the call returns at once.
                guardedLoad = !isVolatile && !isWrite && isReference(descriptor);
                if (isVolatile && isWrite) {
                    emitVolatileStore(hookOwner, isStatic, descriptor, identifier);
                } else if (isWrite && !isStatic && "Z".equals(descriptor)) {
                    emitFlagStore(owner, name, identifier);
                } else if (isWrite && !isStatic && FlagTakeAnalysis.isFlagStore(opcode, descriptor)) {
                    emitOwnerStore(identifier);
                } else if ((isVolatile || guardedLoad) && !isStatic) {
                    // A copy of the receiver waits under the load, for the call after it (#742).
                    super.visitInsn(Opcodes.DUP);
                }
                volatileLoad = isVolatile && !isWrite;
                notePublication(owner, name, isWrite, isVolatile);
            } else if (constructionWrite && weaveFieldInstructions && shouldWeave(owner)
                    && !thisIsUninitialised && isVolatile(owner, name)) {
                // A constructor's write records no access, but a volatile one is still a release:
                // a reader that sees the value is ordered after everything the thread did before
                // it, which is how a flag set in a constructor publishes safely (#813). Only after
                // the super constructor has run, when the receiver may be passed to a method.
                emitVolatileStore(owner, false, descriptor, identifier);
            }
            super.visitFieldInsn(opcode, owner, name, descriptor);
            // The constant belonged to this instruction if to any: what follows stores something
            // else (#1416).
            noteConstant(null);
            if (volatileLoad) {
                emitVolatileLoad(hookOwner, isStaticAccess, descriptor, identifier, "volatileLoad");
            } else if (guardedLoad) {
                emitVolatileLoad(hookOwner, isStaticAccess, descriptor, identifier, "guardedLoad");
            }
        }

        /**
         * {@return the descriptor of the value parameter of a volatile hook for a field of type
         * {@code descriptor}}: one overload per stack shape, so the value is passed as the field
         * instruction's own operand, never boxed. The sub-{@code int} primitives travel as the
         * {@code int} they are on the stack.
         */
        private static String volatileHookValue(String descriptor) {
            return switch (descriptor.charAt(0)) {
                case 'J', 'F', 'D' -> descriptor;
                case 'L', '[' -> "Ljava/lang/Object;";
                default -> "I";
            };
        }

        /** Pushes the declaring class a static field's hooks name as its owner, or {@code null}. */
        private void pushStaticOwner(String owner) {
            if (classConstantsUsable) {
                super.visitLdcInsn(Type.getObjectType(owner));
            } else {
                super.visitInsn(Opcodes.ACONST_NULL);
            }
        }

        /**
         * Hands a volatile write's value to {@code TelemetryRegistry.volatileStore} just before the
         * store, which is the release a read of that value acquires (#742).
         *
         * <p>Stack-neutral and branch-free: the field instruction's operands are copied, the call
         * consumes the copies with the identifier, and the store sees exactly what it did. A
         * category-2 value under a receiver cannot be copied with one instruction, so it takes the
         * six that bring {@code obj, value} back above a copy of themselves.
         */
        private void emitVolatileStore(String owner, boolean isStatic, String descriptor,
                                       String identifier) {
            boolean wide = isCategoryTwo(descriptor);
            if (isStatic) {
                super.visitInsn(wide ? Opcodes.DUP2 : Opcodes.DUP); // v -> v, v
                pushStaticOwner(owner);                            //   -> v, v, class
                if (wide) {
                    super.visitInsn(Opcodes.DUP_X2);               //   -> v, class, v, class
                    super.visitInsn(Opcodes.POP);                  //   -> v, class, v
                } else {
                    super.visitInsn(Opcodes.SWAP);                 //   -> v, class, v
                }
            } else if (wide) {
                super.visitInsn(Opcodes.DUP2_X1);                  // obj, v -> v, obj, v
                super.visitInsn(Opcodes.POP2);                     //        -> v, obj
                super.visitInsn(Opcodes.DUP_X2);                   //        -> obj, v, obj
                super.visitInsn(Opcodes.DUP_X2);                   //        -> obj, obj, v, obj
                super.visitInsn(Opcodes.POP);                      //        -> obj, obj, v
                super.visitInsn(Opcodes.DUP2_X1);                  //        -> obj, v, obj, v
            } else {
                super.visitInsn(Opcodes.DUP2);                     // obj, v -> obj, v, obj, v
            }
            super.visitLdcInsn(identifier);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "volatileStore",
                    "(Ljava/lang/Object;" + volatileHookValue(descriptor) + "Ljava/lang/String;)V",
                    false);
        }

        /**
         * Hands the value of a store to a plain {@code boolean} field to {@code TelemetryRegistry.flagStore}
         * just before the store, with whether {@link FlagTakeAnalysis} found that it takes the flag, as a
         * pool's {@code if (!item.inUse) item.inUse = true} does (#2270). A store to an object the method made
         * takes it only when it changes the field, which nobody else has seen: the hook gets what is there.
         */
        private void emitFlagStore(String owner, String name, String identifier) {
            super.visitInsn(Opcodes.DUP2);                         // obj, v -> obj, v, obj, v
            if (flagTakes.ofNew().get(flagStores - 1)) {
                super.visitInsn(Opcodes.SWAP);
                super.visitInsn(Opcodes.DUP_X1);                   //        -> obj, v, obj, v, obj
                super.visitFieldInsn(Opcodes.GETFIELD, owner, name, "Z");
                super.visitLdcInsn(identifier);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "flagStoreToNew",
                        "(Ljava/lang/Object;ZZLjava/lang/String;)V", false);
                return;
            }
            super.visitLdcInsn(identifier);
            super.visitInsn(flagTakes.looked().get(flagStores - 1) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "flagStore",
                    "(Ljava/lang/Object;ZLjava/lang/String;Z)V", false);
        }

        /** {@link #emitFlagStore} for a plain {@code Thread} field, {@code owner = Thread.currentThread()} (#2273). */
        private void emitOwnerStore(String identifier) {
            super.visitInsn(Opcodes.DUP2);                         // obj, v -> obj, v, obj, v
            super.visitLdcInsn(identifier);
            super.visitInsn(flagTakes.looked().get(flagStores - 1) ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownerStore",
                    "(Ljava/lang/Object;Ljava/lang/Thread;Ljava/lang/String;Z)V", false);
        }

        /**
         * Hands a volatile read's value to {@code TelemetryRegistry.volatileLoad} just after the
         * load, which is where the read acquires what the write it saw published (#742, #804), or
         * a plain reference load's to {@code guardedLoad}, which acquires what a store of that
         * object under a lock the reader holds published (#1247): {@code hook} names which.
         *
         * <p>Stack-neutral and branch-free: an instance load left the receiver copied by the
         * {@code DUP} before it under the loaded value, which is moved beneath the pair and copied;
         * a static load has the class pushed and swapped in. The call consumes owner, value and
         * identifier, and leaves exactly the loaded value.
         */
        private void emitVolatileLoad(String owner, boolean isStatic, String descriptor,
                                      String identifier, String hook) {
            boolean wide = isCategoryTwo(descriptor);
            if (isStatic) {
                super.visitInsn(wide ? Opcodes.DUP2 : Opcodes.DUP); // v -> v, v
                pushStaticOwner(owner);                            //   -> v, v, class
                if (wide) {
                    super.visitInsn(Opcodes.DUP_X2);               //   -> v, class, v, class
                    super.visitInsn(Opcodes.POP);                  //   -> v, class, v
                } else {
                    super.visitInsn(Opcodes.SWAP);                 //   -> v, class, v
                }
            } else {
                super.visitInsn(wide ? Opcodes.DUP2_X1 : Opcodes.DUP_X1); // obj, v -> v, obj, v
            }
            super.visitLdcInsn(identifier);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, hook,
                    "(Ljava/lang/Object;" + volatileHookValue(descriptor) + "Ljava/lang/String;)V",
                    false);
        }
    }
}
