package se.deversity.asynctest.agent;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.security.MessageDigest;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.BitSet;
import java.util.Deque;
import java.util.ArrayDeque;
import java.time.Duration;
import java.util.Formatter;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.zip.Checksum;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.SortedSet;
import java.util.Stack;
import java.util.Timer;
import java.util.TimerTask;
import java.util.Vector;
import java.util.Queue;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.Comparator;
import java.util.function.BinaryOperator;
import java.util.stream.Collector;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Exchanger;
import java.util.concurrent.Phaser;
import java.util.concurrent.Executor;
import java.util.stream.DoubleStream;
import java.util.stream.LongStream;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.function.IntToLongFunction;
import java.util.function.IntToDoubleFunction;
import java.util.function.LongToIntFunction;
import java.util.function.LongToDoubleFunction;
import java.util.function.DoubleToIntFunction;
import java.util.function.DoubleToLongFunction;
import java.util.function.IntUnaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntBinaryOperator;
import java.util.function.ObjIntConsumer;
import java.util.function.ToIntFunction;
import java.util.function.LongUnaryOperator;
import java.util.function.LongPredicate;
import java.util.function.LongFunction;
import java.util.function.LongBinaryOperator;
import java.util.function.ObjLongConsumer;
import java.util.function.ToLongFunction;
import java.util.function.DoubleUnaryOperator;
import java.util.function.DoublePredicate;
import java.util.function.DoubleFunction;
import java.util.function.DoubleBinaryOperator;
import java.util.function.ObjDoubleConsumer;
import java.util.function.ToDoubleFunction;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;
import java.util.function.IntConsumer;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.Attribute;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.ConstantDynamic;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.jar.asm.TypePath;
import net.bytebuddy.pool.TypePool;

import se.deversity.vibetags.annotations.AIContract;

/**
 * Rewrites collection and lock calls in woven code so the detectors see the receiver itself.
 *
 * <h2>Why substitution rather than more field weaving</h2>
 *
 * <p>{@link FieldAccessWeaver} makes a field access visible, which is enough for a class that
 * mutates its own fields and blind for a class that keeps its state in a collection: the write that
 * races happens inside {@code java.util.HashMap}, and {@code java.} is on the ignore list for good
 * reasons that are not going to change. What the detectors need there is not the field but the
 * receiver of the call, and substituting the invocation with a static hook whose first parameter is
 * the receiver hands it over without spilling arguments: the hook consumes exactly the stack the
 * original call consumed and leaves the same value behind, so the operand stack shape at every
 * instruction is unchanged, no branch is introduced, and no member is added. That is what keeps
 * this safe under {@code disableClassFormatChanges()} on the retransformation path, on the same
 * reasoning the field weaver documents.
 *
 * <h2>Why a hand-rolled visitor rather than {@code MemberSubstitution}</h2>
 *
 * <p>Byte Buddy's {@code MemberSubstitution} performed the same rewrite, but its method visitor
 * also parses every {@code invokedynamic} instruction's bootstrap arguments into constants, and
 * as of Byte Buddy 1.18.12 that parsing reads a field method handle's descriptor as if it were a
 * method descriptor ({@code JavaConstant.MethodHandle.ofAsm} calls {@code Type.getMethodType} on
 * it unconditionally). Every Java record's {@code equals}/{@code hashCode}/{@code toString} calls
 * {@code ObjectMethods.bootstrap} with exactly such handles, so every record in a woven package
 * failed to instrument with a {@code StringIndexOutOfBoundsException}. This visitor rewrites the
 * instruction kinds it is about, {@code invokevirtual}/{@code invokeinterface} on a table entry and
 * a lambda factory's implementation handle that names one (#550), and passes everything else through
 * untouched, every other {@code invokedynamic} included.
 *
 * <p>The matching preserves the old semantics: the call site's method name and full descriptor
 * must equal the hook's, receiver excluded, and the owner must be a subtype of the entry's
 * interface, resolved through the type pool. A descriptor that differs, a covariant override for
 * an entry that does not pin its return type, or an owner the pool cannot resolve is skipped and
 * simply not recorded, which can only lose an observation, never invent one or change behaviour.
 * {@code invokespecial} is never rewritten: a decorator's {@code super.get(...)} must keep its
 * dispatch, or the substitution would re-dispatch virtually into the override and recurse.
 *
 * <h2>Why an explicit table</h2>
 *
 * <p>One entry per invocation shape, rather than a blanket match. A user can read this list and
 * know what is observed; the overhead is bounded by it; and the erased signature of each hook is
 * checked at build time by {@code CollectionAccessWeaverTest} rather than discovered as a
 * {@code NoSuchMethodError} inside somebody's suite.
 *
 * @since 1.9.8
 */
@AIContract(reason = "The hook class name and the method names here are the other half of AgentCollectionHooks and AgentLockHooks: they are matched by erased signature at weave time, so renaming a hook or changing a parameter type breaks weaving with a NoSuchMethodError inside user code rather than at compile time. Each substitution must consume exactly the stack its original invocation consumed - stack-shape-neutral and member-free is what keeps retransformation safe under disableClassFormatChanges(). The visitor changes exactly one kind of invokedynamic: a LambdaMetafactory metafactory or non-serializable altMetafactory whose implementation handle matches a table entry is pointed at that entry's hook, so a method reference such as builder::append is observed (#550). Every other bootstrap, ObjectMethods for records above all, must pass through as the same argument array, read only through ASM's Handle: parsing bootstrap constants is what made every Java record fail to instrument when this went through MemberSubstitution, and a rewritten serializable lambda would fail to deserialize. Collection weaving is opt-in (collections=true) because it instruments every listed call in every matched class. The one-instruction lookahead behind whenResultDiscarded and whenResultTested is a flag meaning the instruction just emitted was a substituted call whose result may be discarded or tested: visitInsn(POP) for a discard hook and visitJumpInsn(IFNE) for a tested hook, which takes the boolean and returns it in front of the jump (#1501), are its only consumers and every other visit method must clear it, because a stale flag would turn an unrelated POP into a call whose parameter does not match the value on the stack, which is a VerifyError in the user's class at load time. SubstitutingVisitorClearsLookaheadEverywhereTest enumerates MethodVisitor to keep that override list complete. Inside a synchronized method, an entry with a synchronized variant (the sleeps, and the queue offers and takes, #796) first loads the method's monitor, ALOAD 0 or an LDC of the class for a static method, which the variant consumes as its last parameter: one more value and no branch, so only maxStack grows, and the substitution wrapper asks for COMPUTE_MAXS itself. A queue offer or take in any other instance method loads this the same way for its hook to probe (#751), except in a constructor, where this may be uninitialised and would not verify, after a store to local 0, and where the stack map frame in force has dropped this from local 0, as a shrinker may (#2055); a synchronized method in that state gets the plain hook. Besides the tested-result call, the instructions the visitor inserts outside a substitution are the loop back-edge call in front of a jump that comes back over a woven Object.wait (#694), and the wait-returned call right after a wait such a loop encloses, which a dry replay of the buffered method finds before the emitting one and which must hand nothing over (#1555): both must stay static ()V calls, because the jump's operands are already on the stack beneath it and anything that took or left a value, or added a branch, would need the frames COMPUTE_MAXS does not recompute.")
final class CollectionAccessWeaver {

    /**
     * The library's own package root, assembled rather than written as a literal for the reason
     * {@code FieldAccessWeaver.IGNORED_OWNERS} documents: the Shade plugin rewrites string literals
     * that look like relocated package names, and a silently rewritten prefix here would stop
     * excluding the very class it exists to protect.
     */
    private static final String LIBRARY_ROOT = String.join(".", "se", "deversity", "asynctest") + ".";

    /** The same root in internal form, for owner names read off a call site (#715). */
    private static final String LIBRARY_ROOT_INTERNAL = LIBRARY_ROOT.replace(".", "/");

    /** The library-side class the substituted collection calls land in. */
    private static final String HOOKS = LIBRARY_ROOT + "AgentCollectionHooks";

    /** The library-side class the substituted lock calls land in. */
    private static final String LOCK_HOOKS = LIBRARY_ROOT + "AgentLockHooks";

    /** The library-side class holding the shared-instance hooks. */
    private static final String SHARED_HOOKS = LIBRARY_ROOT + "AgentSharedInstanceHooks";

    /** The library-side class holding the coordination-primitive hooks. */
    private static final String CONCURRENCY_HOOKS = LIBRARY_ROOT + "AgentConcurrencyUtilHooks";

    /** The library-side class holding the static-call hooks. */
    private static final String STATIC_HOOKS = LIBRARY_ROOT + "AgentSleepHooks";

    /** The library-side class holding the wait/notify hooks and the loop back-edge hook. */
    private static final String MONITOR_HOOKS = LIBRARY_ROOT + "AgentMonitorHooks";

    /** The library-side class holding the explicit-GC hook. */
    private static final String GC_HOOKS = LIBRARY_ROOT + "AgentGcHooks";
    private static final String IO_HOOKS = LIBRARY_ROOT + "AgentIoHooks";

    /** The library-side class holding the zip operation and close hooks (#2180). */
    private static final String CLOSE_HOOKS = LIBRARY_ROOT + "AgentCloseHooks";

    /** The library-side class holding the fork and join hooks (#2290). */
    private static final String FORK_JOIN_HOOKS = LIBRARY_ROOT + "AgentForkJoinHooks";

    /** The library-side class holding what a {@code FutureTask} subclass says as it is made done. */
    private static final String FUTURE_TASK_HOOKS = LIBRARY_ROOT + "AgentFutureTaskHooks";

    /** The library-side class holding the thread start and daemon hooks. */
    private static final String THREAD_HOOKS = LIBRARY_ROOT + "AgentThreadHooks";

    /** What {@code Headers} of the JDK's HTTP server declares itself (#2309). */
    private static final String HTTP_HEADERS_HOOKS = LIBRARY_ROOT + "AgentHttpHeadersHooks";

    private CollectionAccessWeaver() {
    }

    /**
     * One weave entry: which invocation to replace, and which hook replaces it.
     *
     * <p>{@code returning} narrows the match to one return type when set. The read-write lock
     * views need it because {@code ReentrantReadWriteLock.readLock()} declares a covariant return
     * type: a call site compiled against the concrete class expects a {@code ReadLock} on the
     * stack and a call site compiled against the interface expects a {@code Lock}, so each needs
     * a hook returning exactly what the instruction it replaces produced.
     */
    // A table row, never compared or hashed.
    @SuppressWarnings("ArrayRecordComponent")
    private record Entry(Class<?> declaredBy, String method, String hook,
                         @org.jspecify.annotations.Nullable Class<?> returning,
                         boolean isStatic,
                         @org.jspecify.annotations.Nullable String synchronizedHook,
                         @org.jspecify.annotations.Nullable String resultDiscardedHook,
                         @org.jspecify.annotations.Nullable String resultTestedHook,
                         @org.jspecify.annotations.Nullable String loopBackEdgeHook,
                         boolean namesItsPlace,
                         @org.jspecify.annotations.Nullable Method narrowed,
                         Class<?>... parameters) {

        Entry(Class<?> declaredBy, String method, String hook,
              @org.jspecify.annotations.Nullable Class<?> returning, boolean isStatic,
              Class<?>... parameters) {
            this(declaredBy, method, hook, returning, isStatic, null, null, null, null, false, null, parameters);
        }

        /** An entry matched by name and arguments alone, whatever the call returns. */
        static Entry call(Class<?> declaredBy, String method, String hook, Class<?>... parameters) {
            return new Entry(declaredBy, method, hook, null, false, parameters);
        }

        /** A no-argument entry matched by its exact return type as well. */
        static Entry view(Class<?> declaredBy, String method, String hook, Class<?> returning) {
            return new Entry(declaredBy, method, hook, returning, false);
        }

        /**
         * A static invocation, matched on the declaring class and the subclasses that inherit the method.
         *
         * <p>Simpler than the virtual case rather than riskier: there is no receiver on the
         * stack, so the hook's descriptor is the call site's descriptor unchanged. A static does not
         * dispatch on subtype, so a subclass that declares the method itself is another method.
         */
        static Entry staticCall(Class<?> declaredBy, String method, String hook,
                                Class<?>... parameters) {
            return new Entry(declaredBy, method, hook, null, true, parameters);
        }

        /**
         * The hook to call instead when the enclosing method is {@code synchronized}.
         *
         * <p>Only meaningful where holding a monitor changes the answer: the sleep, and the queue
         * offers and takes whose hand-off only a shared lock makes (#796). It takes the same
         * arguments plus the monitor, receiver first for a virtual call as ever, and the weaver
         * loads that monitor at the call site: {@code this} for an instance method, the class for
         * a static one. A virtual entry, which today means a queue row, also gets the variant in an
         * instance method that is not {@code synchronized}, other than a constructor, with
         * {@code this} as a monitor that may or may not be held: a {@code synchronized} method that
         * hands the queue call to a helper holds it there too, so its hook asks (#751).
         */
        Entry whenSynchronized(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, hook,
                    resultDiscardedHook, resultTestedHook, loopBackEdgeHook, namesItsPlace, narrowed, parameters);
        }

        /**
         * The hook to hand the result to when the call site discards it.
         *
         * <p>Only meaningful where a discarded return value is itself the defect, which today is
         * {@code BlockingQueue.offer}: a {@code false} nobody read is an element dropped on the
         * floor, where a {@code false} the caller branched on is backpressure working. The
         * bytecode tells them apart - a discarded result is a {@code POP} immediately after the
         * invocation, a checked one is {@code IFNE}, {@code ISTORE} or {@code IRETURN} - so the
         * weaver replaces that {@code POP}, and only that {@code POP}, with a call to this hook.
         * It takes the popped value and returns nothing, which makes it stack-identical to the
         * instruction it replaces and keeps it inside the no-frames constraint (#454).
         */
        Entry whenResultDiscarded(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    hook, resultTestedHook, loopBackEdgeHook, namesItsPlace, narrowed, parameters);
        }

        /**
         * The hook to hand a {@code boolean} result to when the call site tests it at once.
         *
         * <p>The other side of {@link #whenResultDiscarded}: meaningful where a result the caller
         * branches on is the caller handling it, which today is the timed
         * {@code CountDownLatch.await}. {@code while (!stop.await(1, MILLISECONDS))} and
         * {@code if (!latch.await(...))} compile to the call followed directly by an {@code IFNE}
         * whose fall-through is the caller's code for a {@code false}, so in front of that jump,
         * and only that jump, the weaver inserts a call to this hook. An {@code IFEQ} there is
         * {@code if (latch.await(...)) { work }}, which drops the work on a timeout and stays the
         * finding. It takes the {@code boolean} and returns it, so the jump consumes what it
         * would have consumed, and it adds no branch and no frame (#1501). A result that is
         * stored, returned or passed on is not tested here and keeps the ordinary hook's verdict:
         * Guava's {@code awaitUninterruptibly} stores and returns it for its own caller.
         */
        Entry whenResultTested(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, hook, loopBackEdgeHook, namesItsPlace, narrowed, parameters);
        }

        /**
         * The hook to call at the back-edge of a loop around this call.
         *
         * <p>Only meaningful where the loop around a call decides what the call means, which today
         * is {@code Object.wait}: {@code while (!ready) wait()} is the idiom and
         * {@code if (!ready) wait()} is the missed-signal bug, and the two call sites are the same
         * instruction (#694). A single pass cannot know at the call whether a later jump comes back
         * over it, so the fact is delivered where it becomes known: in front of every jump whose
         * target label was visited before this call, the weaver inserts a call to this hook. It
         * takes nothing and returns nothing, so it is stack-neutral whatever operands the jump is
         * about to consume, adds no branch and no frame, and runs whether or not a conditional
         * jump is then taken, which is what a loop with its test at the bottom needs.
         */
        Entry whenInsideLoop(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, resultTestedHook, hook, namesItsPlace, narrowed, parameters);
        }

        /**
         * Hands the hook that records this call where it is in the code (#1828).
         *
         * <p>Meaningful where a finding is decided long after the call, so no stack names it any
         * more: a lock still held, a value left in a thread-local, a dropped future whose task
         * failed. The place is a constant, {@code com.example.Orders#place(Orders.java:42)}, pushed
         * as the last argument of an overload of the hook that takes one more {@code String}: of
         * the discarded-result hook when the entry has one, else of the ordinary hook. One value
         * deeper and no branch, as for a monitor. A method reference has no line of its own and
         * keeps the plain hook.
         */
        Entry namingItsPlace() {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, resultTestedHook, loopBackEdgeHook, true, narrowed, parameters);
        }

        /**
         * The same row for the calls that name {@code override}, which a JDK type declares with narrower types than this
         * entry's method. The hook stays the same: it takes the wider types, and the weaver casts what it returns.
         */
        Entry narrowedTo(Method override) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, resultTestedHook, loopBackEdgeHook, namesItsPlace, override, parameters);
        }

        /** {@return the type a call has to name, or a subtype of it} */
        Class<?> owner() {
            return narrowed == null ? declaredBy : narrowed.getDeclaringClass();
        }

        /** {@return the parameters the call names} */
        Class<?>[] callParameters() {
            return narrowed == null ? parameters : narrowed.getParameterTypes();
        }
    }

    /**
     * {@return every substituted call site, as {@code owner#method(paramType, ...)}}
     *
     * <p>Exists for {@code WovenOverloadCoverageTest}, which is the gate behind #434. The weaver
     * matches an exact descriptor, so an overload that is not in a table here is not woven, is
     * not observed, and produces silence indistinguishable from correct code. That is invisible
     * from the outside: nothing in a build fails, and the detector for it simply never speaks.
     * Handing the table out lets a test enumerate the receiver's real overloads and insist each
     * one is either woven or excused by name.
     *
     * <p>Deliberately a formatted string rather than the {@code Entry} record. The record is an
     * implementation detail that carries hook names and dispatch flags a coverage test has no
     * business reading, and a test that matched on it would break on every internal change.
     */
    static Set<String> wovenCallSites() {
        Set<String> sites = new LinkedHashSet<>();
        wovenCallSitesByTable().values().forEach(sites::addAll);
        return sites;
    }

    /**
     * {@return every substituted call site, in the form {@link #wovenCallSites} uses, by table name}
     *
     * <p>Exists for {@code CrossTableOverlapTest}: a call is substituted once, by whichever table's
     * wrapper sees it first, so a row that another table also matches is dead without any build
     * failing (a {@code Scanner.hasNext()} the {@code Iterator} row took, #2206).
     */
    static Map<String, Set<String>> wovenCallSitesByTable() {
        Map<String, Set<String>> byTable = new LinkedHashMap<>();
        tablesByName().forEach((name, table) -> {
            Set<String> sites = new LinkedHashSet<>();
            for (Entry entry : table) {
                sites.add(siteOf(entry));
            }
            byTable.put(name, sites);
        });
        return byTable;
    }

    /**
     * {@return how many rows each table has, by the names {@link #wovenCallSitesByTable} uses}, so a
     * test can see a row listed twice, which the set of call sites folds into one (#2250 review)
     */
    static Map<String, Integer> rowCountsByTable() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        tablesByName().forEach((name, table) -> counts.put(name, table.size()));
        return counts;
    }

    /** {@return every substitution table, by its field name, in the order the agent registers them} */
    private static Map<String, List<Entry>> tablesByName() {
        Map<String, List<Entry>> tables = new LinkedHashMap<>();
        tables.put("ENTRIES", ENTRIES);
        tables.put("LOCK_ENTRIES", LOCK_ENTRIES);
        tables.put("SHARED_INSTANCE_ENTRIES", SHARED_INSTANCE_ENTRIES);
        tables.put("CONCURRENCY_ENTRIES", CONCURRENCY_ENTRIES);
        tables.put("MONITOR_ENTRIES", MONITOR_ENTRIES);
        tables.put("STATIC_ENTRIES", STATIC_ENTRIES);
        tables.put("GC_ENTRIES", GC_ENTRIES);
        tables.put("THREAD_ENTRIES", THREAD_ENTRIES);
        tables.put("IO_ENTRIES", IO_ENTRIES);
        tables.put("CLOSE_ENTRIES", CLOSE_ENTRIES);
        tables.put("FORK_JOIN_ENTRIES", FORK_JOIN_ENTRIES);
        tables.put("HTTP_HEADERS_ENTRIES", HTTP_HEADERS_ENTRIES);
        return tables;
    }

    /** {@return {@code entry} as {@code owner#method(parameter, ...)}, the form {@link #wovenCallSites} uses} */
    private static String siteOf(Entry entry) {
        StringBuilder site = new StringBuilder(entry.owner().getName())
                .append('#').append(entry.method()).append('(');
        Class<?>[] parameters = entry.callParameters();
        for (int i = 0; i < parameters.length; i++) {
            if (i > 0) {
                site.append(", ");
            }
            site.append(parameters[i].getName());
        }
        return site.append(')').toString();
    }

    /** {@return {@code rows}, and each again for the {@link NarrowingTypes} that declare its method with narrower types} */
    private static List<Entry> withNarrowed(List<Entry> rows) {
        List<Entry> all = new ArrayList<>(rows);
        for (Entry row : rows) {
            if (!row.isStatic()) {
                for (Method narrower : NarrowingTypes.narrowed(row.declaredBy(), row.method(), row.parameters())) {
                    all.add(row.narrowedTo(narrower));
                }
            }
        }
        return List.copyOf(all);
    }

    private static final List<Entry> ENTRIES = withNarrowed(List.of(
            Entry.call(Map.class, "put", "mapPut", Object.class, Object.class),
            // EnumMap narrows put's key to Enum, so a call compiled against the class carries a
            // descriptor the row above does not match. Its other methods keep Map's.
            Entry.call(java.util.EnumMap.class, "put", "enumMapPut", Enum.class, Object.class),
            Entry.call(Map.class, "get", "mapGet", Object.class),
            Entry.call(Map.class, "remove", "mapRemove", Object.class),
            // The conditional two-argument removal, which is a mutation like its sibling (#440).
            Entry.call(Map.class, "remove", "mapRemove", Object.class, Object.class),
            // The whole-map removal, for the values put back over it (#1945).
            Entry.call(Map.class, "clear", "mapClear"),
            Entry.call(Map.class, "containsKey", "mapContainsKey", Object.class),
            // The keyless checks of a check-then-act, if (map.size() < LIMIT) map.put(k, v) (#1249).
            Entry.call(Map.class, "size", "mapSize"),
            Entry.call(Map.class, "isEmpty", "mapIsEmpty"),
            // The atomic per-key updates (#1245): the hook holds a per-(map, key) stand-in for the
            // lock a ConcurrentHashMap takes inside the JDK, and calls any other map as is.
            Entry.call(Map.class, "compute", "mapCompute", Object.class, BiFunction.class),
            Entry.call(Map.class, "computeIfPresent", "mapComputeIfPresent", Object.class,
                    BiFunction.class),
            Entry.call(Map.class, "computeIfAbsent", "mapComputeIfAbsent", Object.class,
                    Function.class),
            Entry.call(Map.class, "merge", "mapMerge", Object.class, Object.class, BiFunction.class),
            // The other ways a value goes into or comes out of a map that publishes it (#1294).
            Entry.call(Map.class, "putIfAbsent", "mapPutIfAbsent", Object.class, Object.class),
            // The rest of the keyed writes, and Properties' string forms of get and put (#2095).
            Entry.call(Map.class, "replace", "mapReplace", Object.class, Object.class),
            Entry.call(Map.class, "replace", "mapReplace", Object.class, Object.class, Object.class),
            Entry.call(Map.class, "putAll", "mapPutAll", Map.class),
            Entry.call(java.util.Properties.class, "getProperty", "propertiesGetProperty", String.class),
            Entry.call(java.util.Properties.class, "getProperty", "propertiesGetProperty", String.class,
                    String.class),
            Entry.call(java.util.Properties.class, "setProperty", "propertiesSetProperty", String.class,
                    String.class),
            Entry.call(Map.class, "getOrDefault", "mapGetOrDefault", Object.class, Object.class),
            Entry.call(Map.class, "forEach", "mapForEach", BiConsumer.class),
            Entry.call(Iterable.class, "forEach", "iterableForEach", Consumer.class),
            Entry.call(Deque.class, "peekFirst", "dequePeekFirst"),
            Entry.call(Deque.class, "peekLast", "dequePeekLast"),
            // A sorted map's navigation reads, whose entries carry the value a put published (#1294).
            Entry.call(NavigableMap.class, "firstEntry", "navigableFirstEntry"),
            Entry.call(NavigableMap.class, "lastEntry", "navigableLastEntry"),
            Entry.call(NavigableMap.class, "floorEntry", "navigableFloorEntry", Object.class),
            Entry.call(NavigableMap.class, "ceilingEntry", "navigableCeilingEntry", Object.class),
            Entry.call(NavigableMap.class, "lowerEntry", "navigableLowerEntry", Object.class),
            Entry.call(NavigableMap.class, "higherEntry", "navigableHigherEntry", Object.class),
            Entry.call(NavigableMap.class, "pollFirstEntry", "navigablePollFirstEntry"),
            Entry.call(NavigableMap.class, "pollLastEntry", "navigablePollLastEntry"),
            // The reads of one element, or of all of them, that a thread-safe collection hands
            // out by another name than get, peek or iterator (#1294).
            Entry.call(Vector.class, "elementAt", "vectorElementAt", int.class),
            Entry.call(Vector.class, "firstElement", "vectorFirstElement"),
            Entry.call(Vector.class, "lastElement", "vectorLastElement"),
            Entry.call(Stack.class, "push", "stackPush", Object.class),
            Entry.call(Stack.class, "peek", "stackPeek"),
            Entry.call(Stack.class, "pop", "stackPop"),
            Entry.call(Deque.class, "getFirst", "dequeGetFirst"),
            Entry.call(Deque.class, "getLast", "dequeGetLast"),
            Entry.call(Deque.class, "descendingIterator", "dequeDescendingIterator"),
            Entry.call(List.class, "getFirst", "listGetFirst"),
            Entry.call(List.class, "getLast", "listGetLast"),
            Entry.call(SortedSet.class, "first", "sortedSetFirst"),
            Entry.call(SortedSet.class, "last", "sortedSetLast"),
            Entry.call(NavigableSet.class, "floor", "navigableSetFloor", Object.class),
            Entry.call(NavigableSet.class, "ceiling", "navigableSetCeiling", Object.class),
            Entry.call(NavigableSet.class, "lower", "navigableSetLower", Object.class),
            Entry.call(NavigableSet.class, "higher", "navigableSetHigher", Object.class),
            Entry.call(NavigableSet.class, "pollFirst", "navigableSetPollFirst"),
            Entry.call(NavigableSet.class, "pollLast", "navigableSetPollLast"),
            Entry.call(Collection.class, "toArray", "collectionToArray"),
            Entry.call(Collection.class, "toArray", "collectionToArray", Object[].class),
            Entry.call(Collection.class, "toArray", "collectionToArray", IntFunction.class),
            Entry.call(Collection.class, "parallelStream", "collectionParallelStream"),
            Entry.call(List.class, "listIterator", "listListIterator"),
            Entry.call(List.class, "listIterator", "listListIterator", int.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "elements", "concurrentMapElements"),
            Entry.call(java.util.Hashtable.class, "elements", "hashtableElements"),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "keys", "concurrentMapKeys"),
            Entry.call(java.util.Hashtable.class, "keys", "hashtableKeys"),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "search", "concurrentMapSearch",
                    long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceValues",
                    "concurrentMapReduceValues", long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceValues",
                    "concurrentMapReduceValues", long.class, Function.class, BiFunction.class),
            // The rest of the bulk reads: what each returns is received too (#1375).
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "searchValues",
                    "concurrentMapSearchValues", long.class, Function.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "searchKeys",
                    "concurrentMapSearchKeys", long.class, Function.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "searchEntries",
                    "concurrentMapSearchEntries", long.class, Function.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduce",
                    "concurrentMapReduce", long.class, BiFunction.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceKeys",
                    "concurrentMapReduceKeys", long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceKeys",
                    "concurrentMapReduceKeys", long.class, Function.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceEntries",
                    "concurrentMapReduceEntries", long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceEntries",
                    "concurrentMapReduceEntries", long.class, Function.class, BiFunction.class),
            // A BitSet is neither a Collection nor a Map, and as unsafe to share as either:
            // set is a read-modify-write of one long word (#1297).
            Entry.call(BitSet.class, "set", "bitSetSet", int.class),
            Entry.call(BitSet.class, "set", "bitSetSet", int.class, boolean.class),
            Entry.call(BitSet.class, "set", "bitSetSet", int.class, int.class),
            Entry.call(BitSet.class, "set", "bitSetSet", int.class, int.class, boolean.class),
            Entry.call(BitSet.class, "clear", "bitSetClear", int.class),
            Entry.call(BitSet.class, "clear", "bitSetClear", int.class, int.class),
            Entry.call(BitSet.class, "clear", "bitSetClear"),
            Entry.call(BitSet.class, "flip", "bitSetFlip", int.class),
            Entry.call(BitSet.class, "flip", "bitSetFlip", int.class, int.class),
            Entry.call(BitSet.class, "and", "bitSetAnd", BitSet.class),
            Entry.call(BitSet.class, "or", "bitSetOr", BitSet.class),
            Entry.call(BitSet.class, "xor", "bitSetXor", BitSet.class),
            Entry.call(BitSet.class, "andNot", "bitSetAndNot", BitSet.class),
            Entry.call(BitSet.class, "get", "bitSetGet", int.class),
            Entry.call(BitSet.class, "get", "bitSetGet", int.class, int.class),
            Entry.call(BitSet.class, "cardinality", "bitSetCardinality"),
            Entry.call(BitSet.class, "nextSetBit", "bitSetNextSetBit", int.class),
            Entry.call(BitSet.class, "nextClearBit", "bitSetNextClearBit", int.class),
            Entry.call(BitSet.class, "length", "bitSetLength"),
            Entry.call(BitSet.class, "isEmpty", "bitSetIsEmpty"),
            // The reads #1305 left out (#1306); and/or/xor/andNot and intersects also record
            // their argument as read, in the hook.
            Entry.call(BitSet.class, "previousSetBit", "bitSetPreviousSetBit", int.class),
            Entry.call(BitSet.class, "previousClearBit", "bitSetPreviousClearBit", int.class),
            Entry.call(BitSet.class, "intersects", "bitSetIntersects", BitSet.class),
            Entry.call(BitSet.class, "size", "bitSetSize"),
            Entry.call(BitSet.class, "stream", "bitSetStream"),
            Entry.call(BitSet.class, "toLongArray", "bitSetToLongArray"),
            Entry.call(BitSet.class, "toByteArray", "bitSetToByteArray"),
            Entry.call(BitSet.class, "equals", "bitSetEquals", Object.class),
            Entry.call(BitSet.class, "hashCode", "bitSetHashCode"),
            Entry.call(BitSet.class, "clone", "bitSetClone"),
            // Iteration, and where a synchronized map's views come from: a wrapper from
            // Collections.synchronized* must be iterated under the monitor it synchronizes on,
            // which for a map's view is the map's.
            Entry.call(Iterable.class, "iterator", "iterableIterator"),
            Entry.call(Collection.class, "stream", "collectionStream"),
            Entry.call(Map.class, "keySet", "mapKeySet"),
            Entry.call(Map.class, "values", "mapValues"),
            Entry.call(Map.class, "entrySet", "mapEntrySet"),
            // Every row that offers into or takes out of a queue has a synchronized-method
            // variant. A plain deque hands an element over only under a lock both sides share, and
            // a synchronized method's monitor has no instruction HeldLocks could see (#796).
            Entry.call(Collection.class, "add", "collectionAdd", Object.class)
                    .whenSynchronized("collectionAdd"),
            Entry.call(Collection.class, "remove", "collectionRemove", Object.class)
                    .whenSynchronized("collectionRemove"),
            Entry.call(Collection.class, "contains", "collectionContains", Object.class),
            Entry.call(Collection.class, "clear", "collectionClear"),
            Entry.call(List.class, "get", "listGet", int.class),
            Entry.call(List.class, "set", "listSet", int.class, Object.class),
            // The index forms a pool kept in a list uses (#1752).
            Entry.call(List.class, "add", "listAddAt", int.class, Object.class),
            Entry.call(List.class, "remove", "listRemoveAt", int.class),
            Entry.call(Queue.class, "offer", "queueOffer", Object.class)
                    .whenSynchronized("queueOffer"),
            Entry.call(Queue.class, "poll", "queuePoll")
                    .whenSynchronized("queuePoll"),
            Entry.call(Queue.class, "peek", "queuePeek"),
            // The check halves of a queue check-then-act, beside peek, and element, an act that
            // reads the head a check vouched for (#1249).
            Entry.call(Queue.class, "isEmpty", "queueIsEmpty"),
            Entry.call(Queue.class, "element", "queueElement"),
            // The entry and removal forms #664 left unwoven (#692). An element that went in
            // through one of these had no recorded offer, so every thread got the #557 excuse,
            // and one that came out through one of these was never a take, so the remover's own
            // accesses read as an alias's.
            Entry.call(Collection.class, "addAll", "collectionAddAll", Collection.class)
                    .whenSynchronized("collectionAddAll"),
            Entry.call(Collection.class, "removeIf", "collectionRemoveIf", Predicate.class),
            // What these call runs under a synchronized wrapper's lock, like forEach (#2269).
            Entry.call(List.class, "sort", "listSort", Comparator.class),
            Entry.staticCall(Collections.class, "sort", "collectionsSort", List.class),
            Entry.staticCall(Collections.class, "sort", "collectionsSort", List.class, Comparator.class),
            Entry.call(List.class, "replaceAll", "listReplaceAll", java.util.function.UnaryOperator.class),
            Entry.call(Map.class, "replaceAll", "mapReplaceAll", BiFunction.class),
            Entry.call(Queue.class, "remove", "queueRemove")
                    .whenSynchronized("queueRemove"),
            Entry.call(Deque.class, "offerFirst", "dequeOfferFirst", Object.class)
                    .whenSynchronized("dequeOfferFirst"),
            Entry.call(Deque.class, "offerLast", "dequeOfferLast", Object.class)
                    .whenSynchronized("dequeOfferLast"),
            Entry.call(Deque.class, "addFirst", "dequeAddFirst", Object.class)
                    .whenSynchronized("dequeAddFirst"),
            Entry.call(Deque.class, "addLast", "dequeAddLast", Object.class)
                    .whenSynchronized("dequeAddLast"),
            Entry.call(Deque.class, "push", "dequePush", Object.class)
                    .whenSynchronized("dequePush"),
            Entry.call(Deque.class, "pollFirst", "dequePollFirst")
                    .whenSynchronized("dequePollFirst"),
            Entry.call(Deque.class, "pollLast", "dequePollLast")
                    .whenSynchronized("dequePollLast"),
            Entry.call(Deque.class, "removeFirst", "dequeRemoveFirst")
                    .whenSynchronized("dequeRemoveFirst"),
            Entry.call(Deque.class, "removeLast", "dequeRemoveLast")
                    .whenSynchronized("dequeRemoveLast"),
            Entry.call(Deque.class, "pop", "dequePop")
                    .whenSynchronized("dequePop"),
            // The blocking and timed forms only BlockingDeque declares. Its untimed offerFirst,
            // offerLast, pollFirst and pollLast are Deque's, woven by the entries above.
            Entry.call(BlockingDeque.class, "putFirst", "blockingDequePutFirst", Object.class),
            Entry.call(BlockingDeque.class, "putLast", "blockingDequePutLast", Object.class),
            Entry.call(BlockingDeque.class, "offerFirst", "blockingDequeOfferFirst",
                    Object.class, long.class, TimeUnit.class),
            Entry.call(BlockingDeque.class, "offerLast", "blockingDequeOfferLast",
                    Object.class, long.class, TimeUnit.class),
            Entry.call(BlockingDeque.class, "takeFirst", "blockingDequeTakeFirst"),
            Entry.call(BlockingDeque.class, "takeLast", "blockingDequeTakeLast"),
            Entry.call(BlockingDeque.class, "pollFirst", "blockingDequePollFirst",
                    long.class, TimeUnit.class),
            Entry.call(BlockingDeque.class, "pollLast", "blockingDequePollLast",
                    long.class, TimeUnit.class)));

    /**
     * The lock table. {@code java.util.concurrent.locks.Lock} is an interface whose implementations
     * live in {@code java.util.concurrent.locks}, where nothing is woven, so the call site is the
     * only place a lock acquisition can be observed at all.
     */
    private static final List<Entry> LOCK_ENTRIES = List.of(
            Entry.call(Lock.class, "lock", "lock").namingItsPlace(),
            Entry.call(Lock.class, "lockInterruptibly", "lockInterruptibly").namingItsPlace(),
            Entry.call(Lock.class, "tryLock", "tryLock").namingItsPlace(),
            Entry.call(Lock.class, "tryLock", "tryLock", long.class, TimeUnit.class).namingItsPlace(),
            Entry.call(Lock.class, "unlock", "unlock"),
            // Condition.await and signal are in MONITOR_ENTRIES (#1255): a loop around an await
            // needs the back-edge hook, and that table is the only one that carries it.
            // The views. Resolving readLock()/writeLock() at the call site is the only place the
            // owner and its view are both in hand; the hooks remember the pair so that acquiring
            // a view records the owner, in shared mode for the read side. The concrete class
            // declares covariant return types, so it needs its own pair of entries.
            Entry.view(ReadWriteLock.class, "readLock", "readLock", Lock.class),
            Entry.view(ReadWriteLock.class, "writeLock", "writeLock", Lock.class),
            Entry.view(ReentrantReadWriteLock.class, "readLock", "readLock",
                    ReentrantReadWriteLock.ReadLock.class),
            Entry.view(ReentrantReadWriteLock.class, "writeLock", "writeLock",
                    ReentrantReadWriteLock.WriteLock.class),
            // StampedLock implements no locking interface and hands back a long, so the concrete
            // class anchors every entry; the hooks record the lock object itself, exclusive for a
            // write stamp and shared for a read stamp. An optimistic read holds nothing a lockset
            // could record, so tryOptimisticRead and validate record nothing there: they mark the
            // start and the outcome of a speculation in the telemetry stream instead (#740).
            Entry.call(StampedLock.class, "writeLock", "writeLock"),
            Entry.call(StampedLock.class, "readLock", "readLock"),
            Entry.call(StampedLock.class, "writeLockInterruptibly", "writeLockInterruptibly"),
            Entry.call(StampedLock.class, "readLockInterruptibly", "readLockInterruptibly"),
            Entry.call(StampedLock.class, "tryWriteLock", "tryWriteLock"),
            Entry.call(StampedLock.class, "tryReadLock", "tryReadLock"),
            Entry.call(StampedLock.class, "tryWriteLock", "tryWriteLock", long.class, TimeUnit.class),
            Entry.call(StampedLock.class, "tryReadLock", "tryReadLock", long.class, TimeUnit.class),
            Entry.call(StampedLock.class, "unlockWrite", "unlockWrite", long.class),
            Entry.call(StampedLock.class, "unlockRead", "unlockRead", long.class),
            Entry.call(StampedLock.class, "unlock", "unlock", long.class),
            Entry.call(StampedLock.class, "tryConvertToWriteLock", "tryConvertToWriteLock", long.class),
            Entry.call(StampedLock.class, "tryConvertToReadLock", "tryConvertToReadLock", long.class),
            Entry.call(StampedLock.class, "tryConvertToOptimisticRead", "tryConvertToOptimisticRead",
                    long.class),
            Entry.call(StampedLock.class, "tryOptimisticRead", "tryOptimisticRead"),
            // A validate whose answer is popped, lock.validate(stamp); as a statement, means the
            // reads it judged are used whatever it said: the discard hook reports a refuted one
            // (#823), the same lookahead as the queue offers.
            Entry.call(StampedLock.class, "validate", "validate", long.class)
                    .whenResultDiscarded("validateResultDiscarded"),
            Entry.view(StampedLock.class, "asReadLock", "asReadLock", Lock.class),
            Entry.view(StampedLock.class, "asWriteLock", "asWriteLock", Lock.class),
            // Its views are the two above; the hook remembers them with the StampedLock as owner
            // before the woven readLock()/writeLock() on the view can name the view instead (#1498).
            Entry.view(StampedLock.class, "asReadWriteLock", "asReadWriteLock", ReadWriteLock.class));

    /**
     * The shared-instance table: JDK types that keep mutable state and are not thread safe.
     *
     * <p>Each of these is routinely cached in a static field because constructing one is
     * expensive, which is exactly how a confined object becomes a shared one. The detectors that
     * report them were reachable only by a hand-written {@code record} call, so the library could
     * see the bug only when the test author already suspected it.
     *
     * <p>The receiver types are concrete and free of thread-safe subclasses on purpose. A call
     * site holding a {@code ThreadLocalRandom} through a {@code Random} reference is the standing
     * counter-example, and it is why {@code Random} is not in this table: substituting there would
     * record instances that were safe all along.
     */
    private static final List<Entry> SHARED_INSTANCE_ENTRIES = withNarrowed(withZlibClose(List.of(
            Entry.call(SimpleDateFormat.class, "format", "format", Date.class),
            Entry.call(SimpleDateFormat.class, "parse", "parse", String.class),
            Entry.call(SimpleDateFormat.class, "parse", "parse",
                    String.class, java.text.ParsePosition.class),
            // The same three calls reached through DateFormat, which is how library code holds a
            // SimpleDateFormat: Jackson keeps them in DateFormat fields, and an owner that is the
            // supertype matched none of the entries above (#542). Listed after them so that a call
            // whose owner is SimpleDateFormat keeps its own hook. DateFormat has stateless and
            // synchronized subclasses too, so these hooks record only a SimpleDateFormat receiver.
            Entry.call(java.text.DateFormat.class, "format", "format", Date.class),
            Entry.call(java.text.DateFormat.class, "parse", "parse", String.class),
            Entry.call(java.text.DateFormat.class, "parse", "parse",
                    String.class, java.text.ParsePosition.class),
            Entry.call(Matcher.class, "find", "find"),
            Entry.call(Matcher.class, "matches", "matches"),
            Entry.call(Matcher.class, "group", "group"),
            // find() then group(1) is the standard idiom, so the group-taking overloads were the
            // common path and the zero-argument one the exception (#434).
            Entry.call(Matcher.class, "group", "group", int.class),
            Entry.call(Matcher.class, "group", "group", String.class),
            Entry.call(Matcher.class, "find", "find", int.class),
            Entry.call(MessageDigest.class, "update", "update", byte[].class),
            Entry.call(MessageDigest.class, "digest", "digest"),
            Entry.call(MessageDigest.class, "digest", "digest", byte[].class),
            Entry.call(MessageDigest.class, "update", "update", byte.class),
            Entry.call(MessageDigest.class, "update", "update",
                    byte[].class, int.class, int.class),
            Entry.call(MessageDigest.class, "update", "update", ByteBuffer.class),
            Entry.call(MessageDigest.class, "digest", "digest",
                    byte[].class, int.class, int.class),
            Entry.call(Calendar.class, "get", "get", int.class),
            Entry.call(Calendar.class, "set", "set", int.class, int.class),
            // Populating a calendar by date is how calendars are actually built; the
            // one-field-at-a-time form is the rarer shape and was the only one woven (#434).
            Entry.call(Calendar.class, "set", "set", int.class, int.class, int.class),
            Entry.call(Calendar.class, "set", "set",
                    int.class, int.class, int.class, int.class, int.class),
            Entry.call(Calendar.class, "set", "set",
                    int.class, int.class, int.class, int.class, int.class, int.class),
            // Every other mutator moves the calendar too, and on the agent path none of them was
            // recorded: a shared calendar driven by add or setTime was invisible (#820). The hook
            // records each the way its effect on the fields calls for.
            Entry.call(Calendar.class, "add", "add", int.class, int.class),
            Entry.call(Calendar.class, "roll", "roll", int.class, int.class),
            Entry.call(Calendar.class, "roll", "roll", int.class, boolean.class),
            Entry.call(Calendar.class, "clear", "clear"),
            Entry.call(Calendar.class, "clear", "clear", int.class),
            Entry.call(Calendar.class, "setTime", "setTime", Date.class),
            Entry.call(Calendar.class, "setTimeInMillis", "setTimeInMillis", long.class),
            Entry.call(Calendar.class, "setTimeZone", "setTimeZone", java.util.TimeZone.class),
            // StringBuilder is final, and every append overload reads count, writes the array
            // and writes count back. The weaver matches an exact descriptor, so listing only two
            // of them left a shared builder appended to with a char - or an Object, or a
            // CharSequence - completely unobserved while the String form was seen. That was found
            // by a corpus row that had to fire and did not (#434). The remaining overloads
            // (char[], float, StringBuffer, and the three-argument forms) are still unwoven and
            // are listed in WovenOverloadCoverageTest rather than left to be rediscovered.
            // String concatenation does not reach here: javac has compiled that to
            // invokedynamic since JDK 9, so only an explicit builder a user shared is woven.
            Entry.call(StringBuilder.class, "append", "append", String.class),
            Entry.call(StringBuilder.class, "append", "append", int.class),
            Entry.call(StringBuilder.class, "append", "append", char.class),
            Entry.call(StringBuilder.class, "append", "append", long.class),
            Entry.call(StringBuilder.class, "append", "append", double.class),
            Entry.call(StringBuilder.class, "append", "append", boolean.class),
            Entry.call(StringBuilder.class, "append", "append", Object.class),
            Entry.call(StringBuilder.class, "append", "append", CharSequence.class),
            // Appends reached through Appendable, which is how a library writes to a builder the
            // caller hands it - Guava's Joiner.appendTo(StringBuilder, ...) delegates to exactly
            // these (#542). The descriptors return Appendable, so a call whose owner is
            // StringBuilder never matches them. Appendable is also StringBuffer and every Writer,
            // so the hooks record only a StringBuilder receiver.
            Entry.call(Appendable.class, "append", "append", CharSequence.class),
            Entry.call(Appendable.class, "append", "append", char.class),
            Entry.call(Appendable.class, "append", "append", CharSequence.class, int.class,
                    int.class),
            // A StringJoiner appends to an internal array with no lock, as a builder does, and is
            // final, so no thread-safe subclass can reach these hooks (#1309).
            Entry.call(java.util.StringJoiner.class, "add", "joinerAdd", CharSequence.class),
            Entry.call(java.util.StringJoiner.class, "merge", "joinerMerge", java.util.StringJoiner.class),
            Entry.call(java.util.StringJoiner.class, "setEmptyValue", "joinerSetEmptyValue",
                    CharSequence.class),
            Entry.call(java.util.StringJoiner.class, "toString", "joinerToString"),
            Entry.call(java.util.StringJoiner.class, "length", "joinerLength"),
            // A StringTokenizer and a BreakIterator each hold a cursor every call moves or reads,
            // like an iterator, and neither has a thread-safe subclass in the JDK (#1322).
            // One Iterator advanced by several threads: hasNext and next read and move one cursor,
            // whatever collection is behind it (#1309). Every for-each in a woven class compiles
            // to these two calls, so the hooks keep no state per call once the iterator has one.
            Entry.call(java.util.Iterator.class, "hasNext", "iteratorHasNext"),
            Entry.call(java.util.Iterator.class, "next", "iteratorNext"),
            Entry.call(java.util.Iterator.class, "remove", "iteratorRemove"),
            // A ServiceLoader finds and keeps its providers in plain fields while it is used, and is
            // final, so no subclass a call site could be holding is thread-safe (#2235).
            Entry.call(java.util.ServiceLoader.class, "iterator", "serviceLoaderIterator"),
            Entry.call(java.util.ServiceLoader.class, "stream", "serviceLoaderStream"),
            Entry.call(java.util.ServiceLoader.class, "findFirst", "serviceLoaderFindFirst"),
            Entry.call(java.util.ServiceLoader.class, "reload", "serviceLoaderReload"),
            Entry.call(java.util.StringTokenizer.class, "hasMoreTokens", "tokenizerHasMoreTokens"),
            Entry.call(java.util.StringTokenizer.class, "nextToken", "tokenizerNextToken"),
            Entry.call(java.util.StringTokenizer.class, "nextToken", "tokenizerNextToken", String.class),
            Entry.call(java.util.StringTokenizer.class, "hasMoreElements", "tokenizerHasMoreElements"),
            Entry.call(java.util.StringTokenizer.class, "nextElement", "tokenizerNextElement"),
            Entry.call(java.util.StringTokenizer.class, "countTokens", "tokenizerCountTokens"),
            Entry.call(java.text.BreakIterator.class, "setText", "breakSetText", String.class),
            Entry.call(java.text.BreakIterator.class, "setText", "breakSetText", java.text.CharacterIterator.class),
            Entry.call(java.text.BreakIterator.class, "first", "breakFirst"),
            Entry.call(java.text.BreakIterator.class, "last", "breakLast"),
            Entry.call(java.text.BreakIterator.class, "next", "breakNext"),
            Entry.call(java.text.BreakIterator.class, "next", "breakNext", int.class),
            Entry.call(java.text.BreakIterator.class, "previous", "breakPrevious"),
            Entry.call(java.text.BreakIterator.class, "following", "breakFollowing", int.class),
            Entry.call(java.text.BreakIterator.class, "preceding", "breakPreceding", int.class),
            Entry.call(java.text.BreakIterator.class, "current", "breakCurrent"),
            Entry.call(java.text.BreakIterator.class, "isBoundary", "breakIsBoundary", int.class),
            Entry.call(java.text.BreakIterator.class, "getText", "breakGetText"),
            // NumberFormat rather than DecimalFormat: the abstract parent is what a field is
            // usually typed as, and neither it nor any JDK subclass is thread safe.
            Entry.call(NumberFormat.class, "format", "format", double.class),
            Entry.call(NumberFormat.class, "format", "format", long.class),
            // Parsing drives the same internal state, and a utility that parses with a format the
            // caller supplies (Spring's NumberUtils.parseNumber) was invisible while only format
            // was woven (#542).
            Entry.call(NumberFormat.class, "parse", "parse", String.class),
            Entry.call(NumberFormat.class, "parse", "parse", String.class,
                    java.text.ParsePosition.class),
            // The two calls java.text.Format declares for every format. format(Object) is how a
            // BigDecimal is formatted, so on a DecimalFormat in money code it is the ordinary
            // call, and it was invisible while format(double) was woven (#1319). A call site's
            // owner is the receiver's static type, DecimalFormat or SimpleDateFormat as often
            // as Format, and each is a subtype of this entry's. Format is also the immutable
            // view of a DateTimeFormatter and any format an application wrote, so the hooks
            // record only a NumberFormat, a SimpleDateFormat or a MessageFormat receiver.
            Entry.call(java.text.Format.class, "format", "format", Object.class),
            Entry.call(java.text.Format.class, "parseObject", "parseObject", String.class),
            // MessageFormat keeps its own parse beside the two above. The static
            // MessageFormat.format(String, Object...) builds an instance per call and has a
            // different descriptor, so it matches nothing here.
            Entry.call(java.text.MessageFormat.class, "parse", "parse", String.class),
            // Mac, Signature and Cipher: every overload of the calls that feed or finish the
            // running state (#1321). init, reset, wrap and unwrap are left alone: a shared
            // primitive that is used is seen at the use.
            Entry.call(javax.crypto.Mac.class, "update", "update", byte.class),
            Entry.call(javax.crypto.Mac.class, "update", "update", byte[].class),
            Entry.call(javax.crypto.Mac.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Mac.class, "update", "update", ByteBuffer.class),
            Entry.call(javax.crypto.Mac.class, "doFinal", "doFinal"),
            Entry.call(javax.crypto.Mac.class, "doFinal", "doFinal", byte[].class),
            Entry.call(javax.crypto.Mac.class, "doFinal", "doFinal", byte[].class, int.class),
            Entry.call(java.security.Signature.class, "update", "update", byte.class),
            Entry.call(java.security.Signature.class, "update", "update", byte[].class),
            Entry.call(java.security.Signature.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(java.security.Signature.class, "update", "update", ByteBuffer.class),
            Entry.call(java.security.Signature.class, "sign", "sign"),
            Entry.call(java.security.Signature.class, "sign", "sign", byte[].class, int.class, int.class),
            Entry.call(java.security.Signature.class, "verify", "verify", byte[].class),
            Entry.call(java.security.Signature.class, "verify", "verify", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class, int.class, int.class, byte[].class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class, int.class, int.class, byte[].class, int.class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", ByteBuffer.class, ByteBuffer.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal"),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class, int.class, byte[].class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class, int.class, byte[].class, int.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", ByteBuffer.class, ByteBuffer.class),
            Entry.call(javax.crypto.Cipher.class, "updateAAD", "updateAAD", byte[].class),
            Entry.call(javax.crypto.Cipher.class, "updateAAD", "updateAAD", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "updateAAD", "updateAAD", ByteBuffer.class),
            // Their init, reset, wrap and unwrap calls (#1324): re-keying a shared primitive uses its
            // one state as much as feeding it, and a key-wrapping Cipher is used through nothing else.
            Entry.call(javax.crypto.Mac.class, "init", "init", java.security.Key.class),
            Entry.call(javax.crypto.Mac.class, "init", "init", java.security.Key.class, java.security.spec.AlgorithmParameterSpec.class),
            Entry.call(javax.crypto.Mac.class, "reset", "reset"),
            Entry.call(java.security.Signature.class, "initSign", "initSign", java.security.PrivateKey.class),
            Entry.call(java.security.Signature.class, "initSign", "initSign", java.security.PrivateKey.class, java.security.SecureRandom.class),
            Entry.call(java.security.Signature.class, "initVerify", "initVerify", java.security.PublicKey.class),
            Entry.call(java.security.Signature.class, "initVerify", "initVerify", java.security.cert.Certificate.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.spec.AlgorithmParameterSpec.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.spec.AlgorithmParameterSpec.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.AlgorithmParameters.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.AlgorithmParameters.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.cert.Certificate.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.cert.Certificate.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "wrap", "wrap", java.security.Key.class),
            Entry.call(javax.crypto.Cipher.class, "unwrap", "unwrap", byte[].class, String.class, int.class),
            Entry.call(Formatter.class, "format", "format", String.class, Object[].class),
            // The locale-taking overload is what an internationalised codebase calls, and it was
            // invisible while its sibling was woven (#434).
            Entry.call(Formatter.class, "format", "format",
                    Locale.class, String.class, Object[].class),
            // ByteBuffer relative reads/writes and cursor mutators. Absolute index overloads do not
            // read or advance position and are left unwoven in WovenOverloadCoverageTest.
            Entry.call(ByteBuffer.class, "get", "get"),
            Entry.call(ByteBuffer.class, "get", "get", byte[].class),
            Entry.call(ByteBuffer.class, "get", "get", byte[].class, int.class, int.class),
            Entry.call(ByteBuffer.class, "put", "put", byte.class),
            Entry.call(ByteBuffer.class, "put", "put", byte[].class),
            Entry.call(ByteBuffer.class, "put", "put", byte[].class, int.class, int.class),
            Entry.call(ByteBuffer.class, "put", "put", ByteBuffer.class),
            Entry.call(ByteBuffer.class, "getInt", "getInt"),
            Entry.call(ByteBuffer.class, "putInt", "putInt", int.class),
            Entry.call(ByteBuffer.class, "getLong", "getLong"),
            Entry.call(ByteBuffer.class, "putLong", "putLong", long.class),
            Entry.call(ByteBuffer.class, "flip", "flip"),
            Entry.call(ByteBuffer.class, "clear", "clear"),
            Entry.call(ByteBuffer.class, "rewind", "rewind"),
            Entry.call(ByteBuffer.class, "compact", "compact"),
            // CharsetEncoder and CharsetDecoder carry multi-step state machines (RESET -> CODING ->
            // END -> FLUSHED) that throw IllegalStateException or corrupt output when shared.
            Entry.call(CharsetEncoder.class, "encode", "encode", CharBuffer.class),
            Entry.call(CharsetEncoder.class, "encode", "encode",
                    CharBuffer.class, ByteBuffer.class, boolean.class),
            Entry.call(CharsetEncoder.class, "flush", "flush", ByteBuffer.class),
            Entry.call(CharsetEncoder.class, "reset", "reset"),
            Entry.call(CharsetDecoder.class, "decode", "decode", ByteBuffer.class),
            Entry.call(CharsetDecoder.class, "decode", "decode",
                    ByteBuffer.class, CharBuffer.class, boolean.class),
            Entry.call(CharsetDecoder.class, "flush", "flush", CharBuffer.class),
            Entry.call(CharsetDecoder.class, "reset", "reset"),
            // Checksum (CRC32, CRC32C, Adler32) accumulates into one unsynchronized int field.
            Entry.call(Checksum.class, "update", "update", int.class),
            Entry.call(Checksum.class, "update", "update", byte[].class),
            Entry.call(Checksum.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(Checksum.class, "update", "update", ByteBuffer.class),
            Entry.call(Checksum.class, "getValue", "getValue"),
            Entry.call(Checksum.class, "reset", "reset"),
            // Deflater and Inflater hold native zlib stream state that is not externally synchronized.
            Entry.call(Deflater.class, "setInput", "setInput", byte[].class),
            Entry.call(Deflater.class, "setInput", "setInput", byte[].class, int.class, int.class),
            Entry.call(Deflater.class, "setInput", "setInput", ByteBuffer.class),
            Entry.call(Deflater.class, "deflate", "deflate", byte[].class),
            Entry.call(Deflater.class, "deflate", "deflate", byte[].class, int.class, int.class),
            Entry.call(Deflater.class, "deflate", "deflate",
                    byte[].class, int.class, int.class, int.class),
            Entry.call(Deflater.class, "deflate", "deflate", ByteBuffer.class),
            Entry.call(Deflater.class, "deflate", "deflate", ByteBuffer.class, int.class),
            Entry.call(Deflater.class, "finish", "finish"),
            Entry.call(Deflater.class, "reset", "reset"),
            Entry.call(Deflater.class, "end", "end"),
            Entry.call(Inflater.class, "setInput", "setInput", byte[].class),
            Entry.call(Inflater.class, "setInput", "setInput", byte[].class, int.class, int.class),
            Entry.call(Inflater.class, "setInput", "setInput", ByteBuffer.class),
            Entry.call(Inflater.class, "inflate", "inflate", byte[].class),
            Entry.call(Inflater.class, "inflate", "inflate", byte[].class, int.class, int.class),
            Entry.call(Inflater.class, "inflate", "inflate", ByteBuffer.class),
            Entry.call(Inflater.class, "reset", "reset"),
            Entry.call(Inflater.class, "end", "end"),
            // SplittableRandom is final and advances its seed with a plain non-atomic += gamma.
            Entry.call(SplittableRandom.class, "nextInt", "nextInt"),
            Entry.call(SplittableRandom.class, "nextInt", "nextInt", int.class),
            Entry.call(SplittableRandom.class, "nextInt", "nextInt", int.class, int.class),
            Entry.call(SplittableRandom.class, "nextLong", "nextLong"),
            Entry.call(SplittableRandom.class, "nextLong", "nextLong", long.class),
            Entry.call(SplittableRandom.class, "nextLong", "nextLong", long.class, long.class),
            Entry.call(SplittableRandom.class, "nextDouble", "nextDouble"),
            Entry.call(SplittableRandom.class, "nextDouble", "nextDouble", double.class),
            Entry.call(SplittableRandom.class, "nextDouble", "nextDouble",
                    double.class, double.class),
            Entry.call(SplittableRandom.class, "nextBoolean", "nextBoolean"),
            Entry.call(SplittableRandom.class, "nextBytes", "nextBytes", byte[].class),
            Entry.call(SplittableRandom.class, "split", "split"),
            Entry.call(SplittableRandom.class, "split", "split",
                    RandomGenerator.SplittableGenerator.class))));

    /**
     * {@code rows} with the {@code Deflater} and {@code Inflater} {@code close()} rows, where those
     * types declare {@code close()}: JDK 25 made both {@code AutoCloseable}, and their close is
     * {@code end()} by spec, so it is the same idempotent close (#2200). Before JDK 25 a
     * {@code close()} on one is a user subclass's own, which the row would replace with {@code end()}
     * without running it (#2250 review), so it is left alone, to {@code LockOwnerCloseWeaver} like any
     * user {@code close()}.
     */
    private static List<Entry> withZlibClose(List<Entry> rows) {
        return appendedWhen(AutoCloseable.class.isAssignableFrom(Deflater.class)
                        && AutoCloseable.class.isAssignableFrom(Inflater.class),
                rows, List.of(Entry.call(Deflater.class, "close", "close"),
                        Entry.call(Inflater.class, "close", "close")));
    }

    /** {@return {@code rows}, followed by {@code extra} when {@code when} holds} */
    static <T> List<T> appendedWhen(boolean when, List<T> rows, List<T> extra) {
        if (!when) {
            return rows;
        }
        List<T> all = new ArrayList<>(rows);
        all.addAll(extra);
        return List.copyOf(all);
    }

    /**
     * The coordination table: {@code java.util.concurrent} primitives whose protocol can be
     * misused.
     *
     * <p>Sharing is the point of these objects, so unlike the shared-instance table what matters
     * is the operation and its outcome. {@code offer} and the timed {@code await} return a
     * boolean that callers routinely discard, and that discarded boolean is the whole finding.
     *
     * <p>These are plumbing rather than domain types: a test author does not think to instrument
     * a latch three layers down in the class under test, which is why the detectors for them were
     * effectively unreachable before the substitution existed.
     */
    private static final List<Entry> CONCURRENCY_ENTRIES = withNarrowed(List.of(
            Entry.call(Semaphore.class, "acquire", "acquire"),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire"),
            Entry.call(Semaphore.class, "release", "release"),
            // The permit-count and timed overloads. A pool sized in permits was invisible, and
            // each permit is recorded separately so that acquire(3)/release(1) reads as the leak
            // of two that it is (#434).
            Entry.call(Semaphore.class, "acquire", "acquire", int.class),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire", int.class),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire", long.class, TimeUnit.class),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire",
                    int.class, long.class, TimeUnit.class),
            Entry.call(Semaphore.class, "release", "release", int.class),
            // The uninterruptible acquires and the drain take permits too; unwoven, the release
            // that returned them read as one with no acquisition before it (#1501).
            Entry.call(Semaphore.class, "acquireUninterruptibly", "acquireUninterruptibly"),
            Entry.call(Semaphore.class, "acquireUninterruptibly", "acquireUninterruptibly", int.class),
            Entry.call(Semaphore.class, "drainPermits", "drainPermits"),
            Entry.call(CountDownLatch.class, "countDown", "countDown"),
            Entry.call(CountDownLatch.class, "getCount", "getCount"),
            Entry.call(CountDownLatch.class, "await", "await"),
            // A timeout the caller reads is handled; one it pops is the finding (#1501).
            Entry.call(CountDownLatch.class, "await", "await", long.class, TimeUnit.class)
                    .whenResultTested("awaitResultTested"),
            // A rendezvous the memory model orders: what each party did before await before what
            // every party does after a normal return from the same generation (#1246).
            Entry.call(CyclicBarrier.class, "await", "await"),
            Entry.call(CyclicBarrier.class, "await", "await", long.class, TimeUnit.class),
            // Every arrival in a phase before every return from waiting for it to advance (#1265).
            Entry.call(Phaser.class, "arriveAndAwaitAdvance", "arriveAndAwaitAdvance"),
            Entry.call(Phaser.class, "arrive", "arrive"),
            Entry.call(Phaser.class, "arriveAndDeregister", "arriveAndDeregister"),
            Entry.call(Phaser.class, "awaitAdvance", "awaitAdvance", int.class),
            Entry.call(Phaser.class, "awaitAdvanceInterruptibly", "awaitAdvanceInterruptibly",
                    int.class),
            Entry.call(Phaser.class, "awaitAdvanceInterruptibly", "awaitAdvanceInterruptibly",
                    int.class, long.class, TimeUnit.class),
            Entry.call(Phaser.class, "getPhase", "getPhase"),
            Entry.call(Phaser.class, "isTerminated", "isTerminated"),
            // The boolean a caller discards is the finding (#454): the POP after either offer
            // becomes a call to offerResultDiscarded, and a branch, store or return is left alone.
            Entry.call(BlockingQueue.class, "offer", "offer", Object.class)
                    .whenResultDiscarded("offerResultDiscarded"),
            Entry.call(BlockingQueue.class, "poll", "poll"),
            Entry.call(BlockingQueue.class, "put", "put", Object.class),
            // A Timer runs its tasks on a thread the JDK starts, so the task is recorded at the
            // schedule and TimerTaskWeaver's hooks attribute that thread while it runs it (#1351).
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, long.class),
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, Date.class),
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, long.class, long.class),
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, Date.class, long.class),
            Entry.call(Timer.class, "scheduleAtFixedRate", "timerScheduleAtFixedRate",
                    TimerTask.class, long.class, long.class),
            Entry.call(Timer.class, "scheduleAtFixedRate", "timerScheduleAtFixedRate",
                    TimerTask.class, Date.class, long.class),
            // The timed forms are what production code reaches for, and neither was woven (#434).
            Entry.call(BlockingQueue.class, "offer", "offer",
                    Object.class, long.class, TimeUnit.class)
                    .whenResultDiscarded("offerResultDiscarded"),
            Entry.call(BlockingQueue.class, "poll", "poll", long.class, TimeUnit.class),
            // take hands the head over like poll, and drainTo empties the queue without naming
            // the elements; unwoven, both left stale offers on record (#664).
            Entry.call(BlockingQueue.class, "take", "take"),
            Entry.call(BlockingQueue.class, "drainTo", "drainTo", Collection.class),
            Entry.call(BlockingQueue.class, "drainTo", "drainTo", Collection.class,
                    int.class),
            // The hand-offs the happens-before model names and nothing else observed (#741): a
            // completion before the join or get that sees it, a submission before its task and
            // the task before its get, each side of an exchange before its partner's return. The
            // Future.get rows match a CompletableFuture.get too, which is the same method.
            Entry.call(CompletableFuture.class, "complete", "complete", Object.class),
            Entry.call(CompletableFuture.class, "completeExceptionally", "completeExceptionally",
                    Throwable.class),
            Entry.call(CompletableFuture.class, "obtrudeValue", "obtrudeValue", Object.class),
            Entry.call(CompletableFuture.class, "obtrudeException", "obtrudeException",
                    Throwable.class),
            Entry.call(CompletableFuture.class, "join", "join"),
            // A dependent stage function runs wrapped, so the thread that runs it is ordered
            // after the registering thread and the completion it follows, and a join of the
            // stage after it (#741). A CompletableFuture never hands its functions back, so the
            // wrapper cannot be seen. A call typed against CompletionStage has a descriptor of its
            // own, so it gets entries of its own; their hooks wrap only for a CompletableFuture.
            Entry.call(CompletableFuture.class, "thenApply", "thenApply", Function.class),
            Entry.call(CompletableFuture.class, "thenApplyAsync", "thenApplyAsync", Function.class),
            Entry.call(CompletableFuture.class, "thenApplyAsync", "thenApplyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenAccept", "thenAccept", Consumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptAsync", "thenAcceptAsync",
                    Consumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptAsync", "thenAcceptAsync",
                    Consumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenRun", "thenRun", Runnable.class),
            Entry.call(CompletableFuture.class, "thenRunAsync", "thenRunAsync", Runnable.class),
            Entry.call(CompletableFuture.class, "thenRunAsync", "thenRunAsync",
                    Runnable.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenCombine", "thenCombine",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletableFuture.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletableFuture.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenAcceptBoth", "thenAcceptBoth",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "runAfterBoth", "runAfterBoth",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletableFuture.class, "applyToEither", "applyToEither",
                    CompletionStage.class, Function.class),
            Entry.call(CompletableFuture.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class),
            Entry.call(CompletableFuture.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "acceptEither", "acceptEither",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletableFuture.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletableFuture.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "runAfterEither", "runAfterEither",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenCompose", "thenCompose", Function.class),
            Entry.call(CompletableFuture.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class),
            Entry.call(CompletableFuture.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "whenComplete", "whenComplete", BiConsumer.class),
            Entry.call(CompletableFuture.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class),
            Entry.call(CompletableFuture.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "handle", "handle", BiFunction.class),
            Entry.call(CompletableFuture.class, "handleAsync", "handleAsync", BiFunction.class),
            Entry.call(CompletableFuture.class, "handleAsync", "handleAsync",
                    BiFunction.class, Executor.class),
            Entry.call(CompletableFuture.class, "exceptionally", "exceptionally", Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "exceptionallyCompose", "exceptionallyCompose",
                    Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class, Executor.class),
            // A task the caller runs itself, with no executor to wrap it (#1307).
            Entry.call(FutureTask.class, "run", "futureTaskRun"),
            Entry.call(Future.class, "get", "get"),
            Entry.call(Future.class, "get", "get", long.class, TimeUnit.class),
            // A poll that answered true read the completion, as a get would have.
            Entry.call(Future.class, "isDone", "isDone"),
            Entry.call(Future.class, "isCancelled", "isCancelled"),
            Entry.call(Future.class, "state", "state"),
            Entry.call(Future.class, "resultNow", "resultNow"),
            Entry.call(Future.class, "exceptionNow", "exceptionNow"),
            Entry.call(CompletableFuture.class, "getNow", "getNow", Object.class),
            Entry.call(CompletableFuture.class, "isCompletedExceptionally", "isCompletedExceptionally"),
            // Whoever finds the future cancelled comes after the thread that cancelled it (#2288).
            Entry.call(Future.class, "cancel", "cancel", boolean.class),
            Entry.call(CompletionStage.class, "thenApply", "thenApply", Function.class),
            Entry.call(CompletionStage.class, "thenApplyAsync", "thenApplyAsync", Function.class),
            Entry.call(CompletionStage.class, "thenApplyAsync", "thenApplyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletionStage.class, "thenAccept", "thenAccept", Consumer.class),
            Entry.call(CompletionStage.class, "thenAcceptAsync", "thenAcceptAsync", Consumer.class),
            Entry.call(CompletionStage.class, "thenAcceptAsync", "thenAcceptAsync",
                    Consumer.class, Executor.class),
            Entry.call(CompletionStage.class, "thenRun", "thenRun", Runnable.class),
            Entry.call(CompletionStage.class, "thenRunAsync", "thenRunAsync", Runnable.class),
            Entry.call(CompletionStage.class, "thenRunAsync", "thenRunAsync",
                    Runnable.class, Executor.class),
            Entry.call(CompletionStage.class, "thenCombine", "thenCombine",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletionStage.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletionStage.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class, Executor.class),
            Entry.call(CompletionStage.class, "thenAcceptBoth", "thenAcceptBoth",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletionStage.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletionStage.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class, Executor.class),
            Entry.call(CompletionStage.class, "runAfterBoth", "runAfterBoth",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletionStage.class, "applyToEither", "applyToEither",
                    CompletionStage.class, Function.class),
            Entry.call(CompletionStage.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class),
            Entry.call(CompletionStage.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class, Executor.class),
            Entry.call(CompletionStage.class, "acceptEither", "acceptEither",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletionStage.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletionStage.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class, Executor.class),
            Entry.call(CompletionStage.class, "runAfterEither", "runAfterEither",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletionStage.class, "thenCompose", "thenCompose", Function.class),
            Entry.call(CompletionStage.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class),
            Entry.call(CompletionStage.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class, Executor.class),
            Entry.call(CompletionStage.class, "whenComplete", "whenComplete", BiConsumer.class),
            Entry.call(CompletionStage.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class),
            Entry.call(CompletionStage.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class, Executor.class),
            Entry.call(CompletionStage.class, "handle", "handle", BiFunction.class),
            Entry.call(CompletionStage.class, "handleAsync", "handleAsync", BiFunction.class),
            Entry.call(CompletionStage.class, "handleAsync", "handleAsync",
                    BiFunction.class, Executor.class),
            Entry.call(CompletionStage.class, "exceptionally", "exceptionally", Function.class),
            Entry.call(CompletionStage.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class),
            Entry.call(CompletionStage.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletionStage.class, "exceptionallyCompose", "exceptionallyCompose",
                    Function.class),
            Entry.call(CompletionStage.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class),
            Entry.call(CompletionStage.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class, Executor.class),
            // A root future the caller pops can never be joined or handled, so a failure of its
            // task reaches nobody; the POP becomes asyncResultDiscarded, as after a submit.
            Entry.staticCall(CompletableFuture.class, "supplyAsync", "supplyAsync", Supplier.class)
                    .whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            Entry.staticCall(CompletableFuture.class, "supplyAsync", "supplyAsync", Supplier.class,
                    Executor.class).whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            // Work that makes a future done which was there before (#2290).
            Entry.call(CompletableFuture.class, "completeAsync", "completeAsync", Supplier.class),
            Entry.call(CompletableFuture.class, "completeAsync", "completeAsync", Supplier.class, Executor.class),
            // A join on allOf orders the caller after every child, and nothing else says so.
            Entry.staticCall(CompletableFuture.class, "allOf", "allOf", CompletableFuture[].class),
            // A join on anyOf orders the caller after the children that are done by then, and
            // one on a copy after the future copied.
            Entry.staticCall(CompletableFuture.class, "anyOf", "anyOf", CompletableFuture[].class),
            Entry.call(CompletableFuture.class, "copy", "copy"),
            Entry.call(CompletableFuture.class, "minimalCompletionStage", "minimalCompletionStage"),
            Entry.call(CompletionStage.class, "toCompletableFuture", "toCompletableFuture"),
            // The deadline a caller puts on a task a woven supplyAsync or runAsync handed over (#2186).
            Entry.call(CompletableFuture.class, "orTimeout", "orTimeout", long.class, TimeUnit.class),
            Entry.call(CompletableFuture.class, "completeOnTimeout", "completeOnTimeout", Object.class,
                    long.class, TimeUnit.class),
            Entry.staticCall(CompletableFuture.class, "runAsync", "runAsync", Runnable.class)
                    .whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            Entry.staticCall(CompletableFuture.class, "runAsync", "runAsync", Runnable.class,
                    Executor.class).whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            // The action of a Cleaner, marked while it runs (#2233).
            Entry.call(java.lang.ref.Cleaner.class, "register", "cleanerRegister", Object.class, Runnable.class),
            // execute wraps its task only on the JDK executors that never hand it back; the
            // hook decides by the executor's exact class (#741, #834).
            Entry.call(Executor.class, "execute", "execute", Runnable.class),
            // On a ThreadPoolExecutor inside a run that wrapper sits in the pool's queue (#1155), so
            // these two give the caller back the task it gave and find it by that task.
            Entry.call(ExecutorService.class, "shutdownNow", "shutdownNow"),
            Entry.call(ExecutorService.class, "shutdown", "shutdown"),
            Entry.call(ExecutorService.class, "isShutdown", "isShutdown"),
            // A pool that terminated orders what its wrapped tasks did before the caller (#1266).
            Entry.call(ExecutorService.class, "awaitTermination", "awaitTermination", long.class,
                    TimeUnit.class),
            Entry.call(ExecutorService.class, "isTerminated", "isTerminated"),
            Entry.call(ThreadPoolExecutor.class, "isTerminating", "isTerminating"),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "isTerminating", "isTerminating"),
            Entry.call(ExecutorService.class, "close", "closeExecutor"),
            // A task of a pool that calls these waits on tasks of its own pool (#1175).
            Entry.call(ExecutorService.class, "invokeAll", "invokeAll", Collection.class),
            Entry.call(ExecutorService.class, "invokeAll", "invokeAll", Collection.class, long.class,
                    TimeUnit.class),
            Entry.call(ExecutorService.class, "invokeAny", "invokeAny", Collection.class),
            Entry.call(ExecutorService.class, "invokeAny", "invokeAny", Collection.class, long.class,
                    TimeUnit.class),
            // The futures of these come back through the service, to whoever takes them (#2290).
            Entry.call(CompletionService.class, "submit", "completionSubmit", Callable.class),
            Entry.call(CompletionService.class, "submit", "completionSubmit", Runnable.class, Object.class),
            Entry.call(CompletionService.class, "take", "completionTake"),
            Entry.call(CompletionService.class, "poll", "completionPoll"),
            Entry.call(CompletionService.class, "poll", "completionPoll", long.class, TimeUnit.class),
            Entry.call(ThreadPoolExecutor.class, "remove", "removeFromPool", Runnable.class),
            // ...and woven code reading the queue sees those tasks, not the wrappers (#1173).
            Entry.call(ThreadPoolExecutor.class, "getQueue", "poolQueue"),
            // A parallel forEach's helpers are common-pool workers no woven call hands anything to,
            // so the action is what carries the run to them (#1156).
            Entry.call(Stream.class, "forEach", "streamForEach", Consumer.class),
            Entry.call(IntStream.class, "forEach", "intStreamForEach", IntConsumer.class),
            Entry.call(LongStream.class, "forEach", "longStreamForEach", LongConsumer.class),
            Entry.call(DoubleStream.class, "forEach", "doubleStreamForEach", DoubleConsumer.class),
            // The same holds for a parallel bulk operation outside the Stream API: a
            // ConcurrentHashMap.forEach given a parallelism threshold, and Arrays.parallelSetAll.
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEach",
                    "concurrentMapForEach", long.class, BiConsumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachKey",
                    "concurrentMapForEachKey", long.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachValue",
                    "concurrentMapForEachValue", long.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachEntry",
                    "concurrentMapForEachEntry", long.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEach",
                    "concurrentMapForEach", long.class, BiFunction.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachKey",
                    "concurrentMapForEachKey", long.class, Function.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachValue",
                    "concurrentMapForEachValue", long.class, Function.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachEntry",
                    "concurrentMapForEachEntry", long.class, Function.class, Consumer.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    Object[].class, IntFunction.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    int[].class, IntUnaryOperator.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    long[].class, IntToLongFunction.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    double[].class, IntToDoubleFunction.class),
            // The rest of a Stream pipeline (#1172): a lambda given to map, filter or peek waits in
            // a slot the terminal operation lends the run to while it runs, and a terminal
            // operation's own lambdas run like forEach's action. A terminal operation not listed
            // here lends nothing, so its pipeline runs unattributed as before.
            Entry.call(Stream.class, "map", "streamMap", Function.class),
            Entry.call(Stream.class, "filter", "streamFilter", Predicate.class),
            Entry.call(Stream.class, "peek", "streamPeek", Consumer.class),
            Entry.call(Stream.class, "forEachOrdered", "streamForEachOrdered", Consumer.class),
            Entry.call(Stream.class, "collect", "streamCollect", Collector.class),
            Entry.call(Stream.class, "collect", "streamCollect", Supplier.class, BiConsumer.class,
                    BiConsumer.class),
            Entry.call(Stream.class, "reduce", "streamReduce", BinaryOperator.class),
            Entry.call(Stream.class, "reduce", "streamReduce", Object.class, BinaryOperator.class),
            Entry.call(Stream.class, "reduce", "streamReduce", Object.class, BiFunction.class,
                    BinaryOperator.class),
            Entry.call(Stream.class, "min", "streamMin", Comparator.class),
            Entry.call(Stream.class, "max", "streamMax", Comparator.class),
            Entry.call(Stream.class, "anyMatch", "streamAnyMatch", Predicate.class),
            Entry.call(Stream.class, "allMatch", "streamAllMatch", Predicate.class),
            Entry.call(Stream.class, "noneMatch", "streamNoneMatch", Predicate.class),
            Entry.call(Stream.class, "toList", "streamToList"),
            Entry.call(Stream.class, "toArray", "streamToArray"),
            Entry.call(Stream.class, "toArray", "streamToArray", IntFunction.class),
            Entry.call(Stream.class, "count", "streamCount"),
            Entry.call(Stream.class, "findFirst", "streamFindFirst"),
            Entry.call(Stream.class, "findAny", "streamFindAny"),
            // Stages that run no lambda carry the woven stages behind them, and the remaining
            // lambda stages wait in slots as map does (#1172).
            Entry.call(Stream.class, "sorted", "streamSorted"),
            Entry.call(Stream.class, "distinct", "streamDistinct"),
            Entry.call(Stream.class, "limit", "streamLimit", long.class),
            Entry.call(Stream.class, "skip", "streamSkip", long.class),
            Entry.call(Stream.class, "parallel", "streamParallel"),
            Entry.call(Stream.class, "sequential", "streamSequential"),
            Entry.call(Stream.class, "unordered", "streamUnordered"),
            Entry.call(Stream.class, "sorted", "streamSorted", Comparator.class),
            Entry.call(Stream.class, "flatMap", "streamFlatMap", Function.class),
            Entry.call(Stream.class, "takeWhile", "streamTakeWhile", Predicate.class),
            Entry.call(Stream.class, "dropWhile", "streamDropWhile", Predicate.class),
            // The last lambda stages, the stages a primitive stream inherits from BaseStream, and a
            // pipeline ended by iterator(), which lends its stages the run call by call (#1172).
            Entry.call(Stream.class, "mapMulti", "streamMapMulti", BiConsumer.class),
            Entry.call(Stream.class, "mapMultiToInt", "streamMapMultiToInt", BiConsumer.class),
            Entry.call(Stream.class, "mapMultiToLong", "streamMapMultiToLong", BiConsumer.class),
            Entry.call(Stream.class, "mapMultiToDouble", "streamMapMultiToDouble", BiConsumer.class),
            Entry.call(IntStream.class, "mapMulti", "intStreamMapMulti", IntStream.IntMapMultiConsumer.class),
            Entry.call(LongStream.class, "mapMulti", "longStreamMapMulti", LongStream.LongMapMultiConsumer.class),
            Entry.call(DoubleStream.class, "mapMulti", "doubleStreamMapMulti",
                    DoubleStream.DoubleMapMultiConsumer.class),
            Entry.call(IntStream.class, "unordered", "intStreamUnordered"),
            Entry.call(LongStream.class, "unordered", "longStreamUnordered"),
            Entry.call(DoubleStream.class, "unordered", "doubleStreamUnordered"),
            Entry.call(Stream.class, "onClose", "streamOnClose", Runnable.class),
            Entry.call(IntStream.class, "onClose", "intStreamOnClose", Runnable.class),
            Entry.call(LongStream.class, "onClose", "longStreamOnClose", Runnable.class),
            Entry.call(DoubleStream.class, "onClose", "doubleStreamOnClose", Runnable.class),
            Entry.call(Stream.class, "iterator", "streamIterator"),
            Entry.call(IntStream.class, "iterator", "intStreamIterator"),
            Entry.call(LongStream.class, "iterator", "longStreamIterator"),
            Entry.call(DoubleStream.class, "iterator", "doubleStreamIterator"),
            // spliterator() the same way, each split it hands out lent call by call (#1240).
            Entry.call(Stream.class, "spliterator", "streamSpliterator"),
            Entry.call(IntStream.class, "spliterator", "intStreamSpliterator"),
            Entry.call(LongStream.class, "spliterator", "longStreamSpliterator"),
            Entry.call(DoubleStream.class, "spliterator", "doubleStreamSpliterator"),
            Entry.call(IntStream.class, "sorted", "intStreamSorted"),
            Entry.call(IntStream.class, "distinct", "intStreamDistinct"),
            Entry.call(IntStream.class, "limit", "intStreamLimit", long.class),
            Entry.call(IntStream.class, "skip", "intStreamSkip", long.class),
            Entry.call(IntStream.class, "parallel", "intStreamParallel"),
            Entry.call(IntStream.class, "sequential", "intStreamSequential"),
            Entry.call(IntStream.class, "flatMap", "intStreamFlatMap", IntFunction.class),
            Entry.call(IntStream.class, "takeWhile", "intStreamTakeWhile", IntPredicate.class),
            Entry.call(IntStream.class, "dropWhile", "intStreamDropWhile", IntPredicate.class),
            Entry.call(IntStream.class, "mapToLong", "intStreamMapToLong", IntToLongFunction.class),
            Entry.call(IntStream.class, "mapToDouble", "intStreamMapToDouble", IntToDoubleFunction.class),
            Entry.call(IntStream.class, "asLongStream", "intStreamAsLongStream"),
            Entry.call(IntStream.class, "asDoubleStream", "intStreamAsDoubleStream"),
            Entry.call(LongStream.class, "sorted", "longStreamSorted"),
            Entry.call(LongStream.class, "distinct", "longStreamDistinct"),
            Entry.call(LongStream.class, "limit", "longStreamLimit", long.class),
            Entry.call(LongStream.class, "skip", "longStreamSkip", long.class),
            Entry.call(LongStream.class, "parallel", "longStreamParallel"),
            Entry.call(LongStream.class, "sequential", "longStreamSequential"),
            Entry.call(LongStream.class, "flatMap", "longStreamFlatMap", LongFunction.class),
            Entry.call(LongStream.class, "takeWhile", "longStreamTakeWhile", LongPredicate.class),
            Entry.call(LongStream.class, "dropWhile", "longStreamDropWhile", LongPredicate.class),
            Entry.call(LongStream.class, "mapToInt", "longStreamMapToInt", LongToIntFunction.class),
            Entry.call(LongStream.class, "mapToDouble", "longStreamMapToDouble", LongToDoubleFunction.class),
            Entry.call(LongStream.class, "asDoubleStream", "longStreamAsDoubleStream"),
            Entry.call(DoubleStream.class, "sorted", "doubleStreamSorted"),
            Entry.call(DoubleStream.class, "distinct", "doubleStreamDistinct"),
            Entry.call(DoubleStream.class, "limit", "doubleStreamLimit", long.class),
            Entry.call(DoubleStream.class, "skip", "doubleStreamSkip", long.class),
            Entry.call(DoubleStream.class, "parallel", "doubleStreamParallel"),
            Entry.call(DoubleStream.class, "sequential", "doubleStreamSequential"),
            Entry.call(DoubleStream.class, "flatMap", "doubleStreamFlatMap", DoubleFunction.class),
            Entry.call(DoubleStream.class, "takeWhile", "doubleStreamTakeWhile", DoublePredicate.class),
            Entry.call(DoubleStream.class, "dropWhile", "doubleStreamDropWhile", DoublePredicate.class),
            Entry.call(DoubleStream.class, "mapToInt", "doubleStreamMapToInt", DoubleToIntFunction.class),
            Entry.call(DoubleStream.class, "mapToLong", "doubleStreamMapToLong", DoubleToLongFunction.class),
            // The same for IntStream, LongStream and DoubleStream, and across the bridges
            // between a Stream and them: mapToInt, mapToLong, mapToDouble, mapToObj and boxed
            // keep the stages behind them in the pipeline they return (#1172).
            Entry.call(Stream.class, "mapToInt", "streamMapToInt", ToIntFunction.class),
            Entry.call(Stream.class, "mapToLong", "streamMapToLong", ToLongFunction.class),
            Entry.call(Stream.class, "mapToDouble", "streamMapToDouble", ToDoubleFunction.class),
            Entry.call(IntStream.class, "map", "intStreamMap", IntUnaryOperator.class),
            Entry.call(IntStream.class, "filter", "intStreamFilter", IntPredicate.class),
            Entry.call(IntStream.class, "peek", "intStreamPeek", IntConsumer.class),
            Entry.call(IntStream.class, "mapToObj", "intStreamMapToObj", IntFunction.class),
            Entry.call(IntStream.class, "boxed", "intStreamBoxed"),
            Entry.call(IntStream.class, "forEachOrdered", "intStreamForEachOrdered", IntConsumer.class),
            Entry.call(IntStream.class, "reduce", "intStreamReduce", int.class, IntBinaryOperator.class),
            Entry.call(IntStream.class, "reduce", "intStreamReduce", IntBinaryOperator.class),
            Entry.call(IntStream.class, "collect", "intStreamCollect", Supplier.class, ObjIntConsumer.class, BiConsumer.class),
            Entry.call(IntStream.class, "anyMatch", "intStreamAnyMatch", IntPredicate.class),
            Entry.call(IntStream.class, "allMatch", "intStreamAllMatch", IntPredicate.class),
            Entry.call(IntStream.class, "noneMatch", "intStreamNoneMatch", IntPredicate.class),
            Entry.call(IntStream.class, "sum", "intStreamSum"),
            Entry.call(IntStream.class, "count", "intStreamCount"),
            Entry.call(IntStream.class, "average", "intStreamAverage"),
            Entry.call(IntStream.class, "min", "intStreamMin"),
            Entry.call(IntStream.class, "max", "intStreamMax"),
            Entry.call(IntStream.class, "summaryStatistics", "intStreamSummaryStatistics"),
            Entry.call(IntStream.class, "toArray", "intStreamToArray"),
            Entry.call(IntStream.class, "findFirst", "intStreamFindFirst"),
            Entry.call(IntStream.class, "findAny", "intStreamFindAny"),
            Entry.call(LongStream.class, "map", "longStreamMap", LongUnaryOperator.class),
            Entry.call(LongStream.class, "filter", "longStreamFilter", LongPredicate.class),
            Entry.call(LongStream.class, "peek", "longStreamPeek", LongConsumer.class),
            Entry.call(LongStream.class, "mapToObj", "longStreamMapToObj", LongFunction.class),
            Entry.call(LongStream.class, "boxed", "longStreamBoxed"),
            Entry.call(LongStream.class, "forEachOrdered", "longStreamForEachOrdered", LongConsumer.class),
            Entry.call(LongStream.class, "reduce", "longStreamReduce", long.class, LongBinaryOperator.class),
            Entry.call(LongStream.class, "reduce", "longStreamReduce", LongBinaryOperator.class),
            Entry.call(LongStream.class, "collect", "longStreamCollect", Supplier.class, ObjLongConsumer.class, BiConsumer.class),
            Entry.call(LongStream.class, "anyMatch", "longStreamAnyMatch", LongPredicate.class),
            Entry.call(LongStream.class, "allMatch", "longStreamAllMatch", LongPredicate.class),
            Entry.call(LongStream.class, "noneMatch", "longStreamNoneMatch", LongPredicate.class),
            Entry.call(LongStream.class, "sum", "longStreamSum"),
            Entry.call(LongStream.class, "count", "longStreamCount"),
            Entry.call(LongStream.class, "average", "longStreamAverage"),
            Entry.call(LongStream.class, "min", "longStreamMin"),
            Entry.call(LongStream.class, "max", "longStreamMax"),
            Entry.call(LongStream.class, "summaryStatistics", "longStreamSummaryStatistics"),
            Entry.call(LongStream.class, "toArray", "longStreamToArray"),
            Entry.call(LongStream.class, "findFirst", "longStreamFindFirst"),
            Entry.call(LongStream.class, "findAny", "longStreamFindAny"),
            Entry.call(DoubleStream.class, "map", "doubleStreamMap", DoubleUnaryOperator.class),
            Entry.call(DoubleStream.class, "filter", "doubleStreamFilter", DoublePredicate.class),
            Entry.call(DoubleStream.class, "peek", "doubleStreamPeek", DoubleConsumer.class),
            Entry.call(DoubleStream.class, "mapToObj", "doubleStreamMapToObj", DoubleFunction.class),
            Entry.call(DoubleStream.class, "boxed", "doubleStreamBoxed"),
            Entry.call(DoubleStream.class, "forEachOrdered", "doubleStreamForEachOrdered", DoubleConsumer.class),
            Entry.call(DoubleStream.class, "reduce", "doubleStreamReduce", double.class, DoubleBinaryOperator.class),
            Entry.call(DoubleStream.class, "reduce", "doubleStreamReduce", DoubleBinaryOperator.class),
            Entry.call(DoubleStream.class, "collect", "doubleStreamCollect", Supplier.class, ObjDoubleConsumer.class, BiConsumer.class),
            Entry.call(DoubleStream.class, "anyMatch", "doubleStreamAnyMatch", DoublePredicate.class),
            Entry.call(DoubleStream.class, "allMatch", "doubleStreamAllMatch", DoublePredicate.class),
            Entry.call(DoubleStream.class, "noneMatch", "doubleStreamNoneMatch", DoublePredicate.class),
            Entry.call(DoubleStream.class, "sum", "doubleStreamSum"),
            Entry.call(DoubleStream.class, "count", "doubleStreamCount"),
            Entry.call(DoubleStream.class, "average", "doubleStreamAverage"),
            Entry.call(DoubleStream.class, "min", "doubleStreamMin"),
            Entry.call(DoubleStream.class, "max", "doubleStreamMax"),
            Entry.call(DoubleStream.class, "summaryStatistics", "doubleStreamSummaryStatistics"),
            Entry.call(DoubleStream.class, "toArray", "doubleStreamToArray"),
            Entry.call(DoubleStream.class, "findFirst", "doubleStreamFindFirst"),
            Entry.call(DoubleStream.class, "findAny", "doubleStreamFindAny"),
            // A submit whose future the caller pops can never be inspected, so the task's
            // exception reaches nobody; the POP becomes submitResultDiscarded, and a store, a
            // return or a get is left alone.
            Entry.call(ExecutorService.class, "submit", "submit", Callable.class)
                    .whenResultDiscarded("submitResultDiscarded").namingItsPlace(),
            Entry.call(ExecutorService.class, "submit", "submit", Runnable.class)
                    .whenResultDiscarded("submitResultDiscarded").namingItsPlace(),
            Entry.call(ExecutorService.class, "submit", "submit", Runnable.class, Object.class)
                    .whenResultDiscarded("submitResultDiscarded").namingItsPlace(),
            // A one-shot scheduled task is the submit shape: a popped future can never be read, so
            // the POP becomes scheduleResultDiscarded (#1281).
            Entry.call(ScheduledExecutorService.class, "schedule", "schedule",
                    Runnable.class, long.class, TimeUnit.class)
                    .whenResultDiscarded("scheduleResultDiscarded").namingItsPlace(),
            Entry.call(ScheduledExecutorService.class, "schedule", "schedule",
                    Callable.class, long.class, TimeUnit.class)
                    .whenResultDiscarded("scheduleResultDiscarded").namingItsPlace(),
            // A periodic task that throws is cancelled for good and its exception lands in a
            // future nobody reads; the hooks schedule it unchanged and hand that future to the
            // ignored-future detector (#1254).
            Entry.call(ScheduledExecutorService.class, "scheduleAtFixedRate", "scheduleAtFixedRate",
                    Runnable.class, long.class, long.class, TimeUnit.class).namingItsPlace(),
            Entry.call(ScheduledExecutorService.class, "scheduleWithFixedDelay",
                    "scheduleWithFixedDelay", Runnable.class, long.class, long.class, TimeUnit.class)
                    .namingItsPlace(),
            // The Executors factories, so a pool the run created is declared as the run's own:
            // ownership is the whole of the shutdown detector's rule, and an executor handed in
            // from outside the run is never declared (#387). Each is a static call, which the
            // static path has reached since #386, and each hook returns exactly what the factory
            // declares, so the stack after it is the stack after the call it replaces.
            Entry.staticCall(Executors.class, "newFixedThreadPool", "newFixedThreadPool", int.class),
            Entry.staticCall(Executors.class, "newFixedThreadPool", "newFixedThreadPool", int.class,
                    ThreadFactory.class),
            Entry.staticCall(Executors.class, "newCachedThreadPool", "newCachedThreadPool"),
            Entry.staticCall(Executors.class, "newCachedThreadPool", "newCachedThreadPool",
                    ThreadFactory.class),
            Entry.staticCall(Executors.class, "newSingleThreadExecutor", "newSingleThreadExecutor"),
            Entry.staticCall(Executors.class, "newSingleThreadExecutor", "newSingleThreadExecutor",
                    ThreadFactory.class),
            Entry.staticCall(Executors.class, "newScheduledThreadPool", "newScheduledThreadPool",
                    int.class),
            Entry.staticCall(Executors.class, "newScheduledThreadPool", "newScheduledThreadPool",
                    int.class, ThreadFactory.class),
            Entry.staticCall(Executors.class, "newSingleThreadScheduledExecutor",
                    "newSingleThreadScheduledExecutor"),
            Entry.staticCall(Executors.class, "newSingleThreadScheduledExecutor",
                    "newSingleThreadScheduledExecutor", ThreadFactory.class),
            Entry.staticCall(Executors.class, "newWorkStealingPool", "newWorkStealingPool"),
            Entry.staticCall(Executors.class, "newWorkStealingPool", "newWorkStealingPool", int.class),
            Entry.staticCall(Executors.class, "newVirtualThreadPerTaskExecutor",
                    "newVirtualThreadPerTaskExecutor"),
            Entry.staticCall(Executors.class, "newThreadPerTaskExecutor", "newThreadPerTaskExecutor",
                    ThreadFactory.class),
            // The unconfigurable wrappers, so a woven execute on one is decided by the executor it
            // forwards to: kotlinx's newSingleThreadContext wraps a ScheduledThreadPoolExecutor
            // this way, and its thread was never attributed to the run (#1107).
            Entry.staticCall(Executors.class, "unconfigurableExecutorService",
                    "unconfigurableExecutorService", ExecutorService.class),
            Entry.staticCall(Executors.class, "unconfigurableScheduledExecutorService",
                    "unconfigurableScheduledExecutorService", ScheduledExecutorService.class),
            // A FutureTask adapted to a Callable is run inside the JDK, out of sight of the run() row (#2299).
            Entry.staticCall(Executors.class, "callable", "executorsCallable", Runnable.class),
            Entry.staticCall(Executors.class, "callable", "executorsCallable", Runnable.class, Object.class),
            Entry.call(Exchanger.class, "exchange", "exchange", Object.class),
            Entry.call(Exchanger.class, "exchange", "exchange", Object.class, long.class,
                    TimeUnit.class),
            // A child process waited for before its output pipe is taken: the wait records which
            // pipes no thread had taken, and each getter records the take, on whichever thread
            // drains. Every hook returns what the call it replaces returns. The start rows hand
            // the detector the builder: on Linux a stderr merged into stdout is still a pipe
            // object, and only redirectErrorStream() says nothing will ever be written to it.
            Entry.call(ProcessBuilder.class, "start", "processBuilderStart"),
            Entry.staticCall(ProcessBuilder.class, "startPipeline", "processBuilderStartPipeline",
                    List.class),
            Entry.call(Process.class, "waitFor", "processWaitFor"),
            Entry.call(Process.class, "waitFor", "processWaitFor", long.class, TimeUnit.class),
            // JDK 25+. Matched by descriptor, so on an older JDK no call site carries it.
            Entry.call(Process.class, "waitFor", "processWaitFor", Duration.class),
            Entry.call(Process.class, "getInputStream", "processInputStream"),
            Entry.call(Process.class, "getErrorStream", "processErrorStream"),
            Entry.call(Process.class, "inputReader", "processInputReader"),
            Entry.call(Process.class, "inputReader", "processInputReader", Charset.class),
            Entry.call(Process.class, "errorReader", "processErrorReader"),
            Entry.call(Process.class, "errorReader", "processErrorReader", Charset.class),
            // A piped stream pair used from one thread (#994): each write is recorded against the
            // reading end its PipedOutputStream is connected to, each read against the pipe. Rows
            // on the piped types only, so a write through a variable typed OutputStream is not seen.
            Entry.call(java.io.PipedOutputStream.class, "write", "pipedWrite", int.class),
            Entry.call(java.io.PipedOutputStream.class, "write", "pipedWrite", byte[].class, int.class,
                    int.class),
            Entry.call(java.io.PipedOutputStream.class, "write", "pipedWrite", byte[].class),
            Entry.call(java.io.PipedInputStream.class, "read", "pipedRead"),
            Entry.call(java.io.PipedInputStream.class, "read", "pipedRead", byte[].class, int.class,
                    int.class),
            Entry.call(java.io.PipedInputStream.class, "read", "pipedRead", byte[].class),
            // Thread-locals used from pooled tasks (#995): each get and set inside a handed task is
            // recorded with the task, so a value an earlier task left behind is told from the
            // task's own, and a remove clears it. A subclass's own overrides still run.
            Entry.call(ThreadLocal.class, "get", "threadLocalGet"),
            Entry.call(ThreadLocal.class, "set", "threadLocalSet", Object.class).namingItsPlace(),
            Entry.call(ThreadLocal.class, "remove", "threadLocalRemove")));

    /**
     * The monitor table: {@code Object.wait}, {@code notify} and {@code notifyAll} (#694), and
     * {@code Condition.await} and {@code signal} (#1048, #1255).
     *
     * <p>The five {@code Object} methods are {@code final}, so a call site carrying one of these
     * names and descriptors is that method whatever owner it was compiled against, and every
     * resolvable owner is assignable to the entry's type; a {@code Condition} call is matched by
     * assignability to the interface, as every other interface entry is. The hooks record on
     * {@code MissedSignalDetector} and {@code ConditionVariableDetector}, which until this table
     * existed could only judge what the body said about itself. Each wait and await carries the
     * loop back-edge hook, because the loop around a wait is what separates the idiom from the bug.
     */
    private static final List<Entry> MONITOR_ENTRIES = List.of(
            Entry.call(Object.class, "wait", "monitorWait").whenInsideLoop("loopBackEdge"),
            Entry.call(Object.class, "wait", "monitorWait", long.class)
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Object.class, "wait", "monitorWait", long.class, int.class)
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Object.class, "notify", "monitorNotify"),
            Entry.call(Object.class, "notifyAll", "monitorNotifyAll"),
            // Condition.await lets the condition's lock go for the wait, as Object.wait lets a
            // monitor go; the hooks tell a controlled schedule so (#1048). Its awaits carry the
            // same back-edge hook and its signals are recorded like notify, so
            // ConditionVariableDetector judges them by MissedSignalDetector's rule (#1255). They
            // moved here from LOCK_ENTRIES: a second table with a back-edge hook would buffer every
            // class twice and share this table's index of waiting methods.
            Entry.call(Condition.class, "await", "conditionAwait").whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "await", "conditionAwait", long.class, TimeUnit.class)
                    .whenResultTested("conditionAwaitResultTested")
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "awaitNanos", "conditionAwaitNanos", long.class)
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "awaitUninterruptibly", "conditionAwaitUninterruptibly")
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "awaitUntil", "conditionAwaitUntil", Date.class)
                    .whenResultTested("conditionAwaitResultTested")
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "signal", "conditionSignal"),
            Entry.call(Condition.class, "signalAll", "conditionSignalAll"));

    /**
     * {@code Object.wait} for a controlled schedule alone, woven when {@link #MONITOR_ENTRIES} is not: with
     * {@code fields=true} or {@code arrays=true} and without {@code collections=true}. Those modes weave
     * monitor entries, so the schedule must hear that a waiter let its monitor go (#2218).
     */
    private static final List<Entry> WAIT_ENTRIES = List.of(
            Entry.call(Object.class, "wait", "scheduledWait"),
            Entry.call(Object.class, "wait", "scheduledWait", long.class),
            Entry.call(Object.class, "wait", "scheduledWait", long.class, int.class));

    /**
     * The static table: calls a detector's input maps onto that are not invoked on a receiver.
     *
     * <p>{@code Thread.sleep} is the reason this path exists. Whether a sleep is a bug depends
     * entirely on whether a lock was held, which the lockset already knows and a stack trace
     * never did, so the two halves only had to be introduced.
     */
    private static final List<Entry> STATIC_ENTRIES = List.of(
            Entry.staticCall(Thread.class, "sleep", "sleep", long.class)
                    .whenSynchronized("sleepHoldingMonitor"),
            // The Duration form is what new code writes since JDK 19, and the two-argument form
            // is the older precision variant. Both were unwoven while the plain long was woven,
            // so a sleep holding a monitor was invisible purely because of how its duration was
            // spelled (#440). The conditional-hook path generalises without change: the weaver
            // derives the monitor-taking descriptor by appending Object to the entry's own
            // parameters, so each needs only its sleepHoldingMonitor overload to exist.
            Entry.staticCall(Thread.class, "sleep", "sleep", Duration.class)
                    .whenSynchronized("sleepHoldingMonitor"),
            Entry.staticCall(Thread.class, "sleep", "sleep", long.class, int.class)
                    .whenSynchronized("sleepHoldingMonitor"),
            // Process-global state every thread reads: a system property and the two JVM
            // defaults, which nothing else in the library covered. Each hook records the write
            // with the locks the thread holds, then performs it.
            Entry.staticCall(System.class, "setProperty", "systemSetProperty", String.class,
                    String.class),
            Entry.staticCall(System.class, "clearProperty", "systemClearProperty", String.class),
            Entry.staticCall(Locale.class, "setDefault", "localeSetDefault", Locale.class),
            Entry.staticCall(Locale.class, "setDefault", "localeSetDefault", Locale.Category.class,
                    Locale.class),
            Entry.staticCall(java.util.TimeZone.class, "setDefault", "timeZoneSetDefault",
                    java.util.TimeZone.class));

    /**
     * The explicit-GC table.
     *
     * <p>{@code System.gc()} is the second user of the static path and the argument for having
     * built it rather than special-casing one call: one more table entry, no more mechanism. It
     * takes no arguments and returns nothing, which makes it the simplest substitution here.
     *
     * <p>{@code Runtime.getRuntime().gc()} is the same request spelled as an {@code invokevirtual}
     * on a receiver, so it is a receiver entry whose hook takes the {@code Runtime} first (#1179).
     * Without it the same collection was reported or not depending on how it was written.
     */
    private static final List<Entry> GC_ENTRIES = List.of(
            Entry.staticCall(System.class, "gc", "gc"),
            Entry.call(Runtime.class, "gc", "runtimeGc"));

    /**
     * What {@code Headers} of the JDK's HTTP server declares itself (#2309): most handlers use nothing else of it. The rest is
     * the {@code Map} rows'. No rows where the runtime image lacks its module.
     */
    private static final List<Entry> HTTP_HEADERS_ENTRIES = NarrowingTypes.httpHeaders()
            .map(headers -> List.of(
                    Entry.call(headers, "add", "headersAdd", String.class, String.class),
                    Entry.call(headers, "set", "headersSet", String.class, String.class),
                    Entry.call(headers, "getFirst", "headersGetFirst", String.class)))
            .orElse(List.of());

    /**
     * The fork/join table (#2290): what hands a {@code ForkJoinTask} over, and what finds one done.
     *
     * <p>The task cannot be wrapped as an executor's is, so the hand-over is left with it and {@link ComputeWeaver} brackets
     * the {@code compute()} that takes it. {@code get}, {@code isDone} and {@code cancel} are the {@code Future} rows of the
     * coordination table. javac names the program's own class as the owner of most of these calls, the static
     * {@code invokeAll} included.
     */
    private static final List<Entry> FORK_JOIN_ENTRIES = List.of(
            Entry.call(java.util.concurrent.ForkJoinTask.class, "fork", "fork"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "join", "join"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "quietlyJoin", "quietlyJoin"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "quietlyJoin", "quietlyJoin", long.class, TimeUnit.class),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "quietlyJoinUninterruptibly", "quietlyJoinUninterruptibly",
                    long.class, TimeUnit.class),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "invoke", "invoke"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "quietlyInvoke", "quietlyInvoke"),
            Entry.staticCall(java.util.concurrent.ForkJoinTask.class, "invokeAll", "invokeAll",
                    java.util.concurrent.ForkJoinTask.class, java.util.concurrent.ForkJoinTask.class),
            Entry.staticCall(java.util.concurrent.ForkJoinTask.class, "invokeAll", "invokeAll",
                    java.util.concurrent.ForkJoinTask[].class),
            Entry.staticCall(java.util.concurrent.ForkJoinTask.class, "invokeAll", "invokeAll", Collection.class),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "isCompletedNormally", "isCompletedNormally"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "isCompletedAbnormally", "isCompletedAbnormally"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "getException", "getException"),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "complete", "complete", Object.class),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "completeExceptionally", "completeExceptionally",
                    Throwable.class),
            Entry.call(java.util.concurrent.ForkJoinTask.class, "quietlyComplete", "quietlyComplete"),
            Entry.staticCall(java.util.concurrent.ForkJoinTask.class, "helpQuiesce", "helpQuiesce"),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "awaitQuiescence", "awaitQuiescence",
                    long.class, TimeUnit.class),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "isQuiescent", "isQuiescent"),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "invoke", "poolInvoke", java.util.concurrent.ForkJoinTask.class),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "submit", "poolSubmit", java.util.concurrent.ForkJoinTask.class),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "lazySubmit", "poolLazySubmit",
                    java.util.concurrent.ForkJoinTask.class),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "externalSubmit", "poolExternalSubmit",
                    java.util.concurrent.ForkJoinTask.class),
            Entry.call(java.util.concurrent.ForkJoinPool.class, "execute", "poolExecute",
                    java.util.concurrent.ForkJoinTask.class));

    /**
     * The close-race table (#2180): a {@code ZipFile}'s, a {@code RandomAccessFile}'s and a {@code Scanner}'s (#2206)
     * operations and {@code close()}, each made inside a bracket {@code ConcurrentCloseRaceDetector} judges.
     *
     * <p>Only a JDK closeable whose close is idempotent by contract belongs here. A woven call
     * site cannot see whether a close won its resource's own gate, so a user type's close cannot
     * be fed from one: its gated twin would fire. A zip's close is the JDK's own, and the hook
     * records it as idempotent, so its closes are judged against operations only. The rows match
     * by assignability, so a call typed to {@code JarFile} reaches the {@code ZipFile} hooks.
     */
    private static final List<Entry> CLOSE_ENTRIES = List.of(
            Entry.call(java.util.zip.ZipFile.class, "getEntry", "zipGetEntry", String.class),
            Entry.call(java.util.zip.ZipFile.class, "getInputStream", "zipGetInputStream",
                    java.util.zip.ZipEntry.class),
            Entry.call(java.util.zip.ZipFile.class, "entries", "zipEntries"),
            Entry.call(java.util.zip.ZipFile.class, "stream", "zipStream"),
            Entry.call(java.util.zip.ZipFile.class, "size", "zipSize"),
            Entry.call(java.util.zip.ZipFile.class, "getComment", "zipGetComment"),
            Entry.call(java.util.jar.JarFile.class, "getJarEntry", "jarGetJarEntry", String.class),
            Entry.call(java.util.jar.JarFile.class, "getManifest", "jarGetManifest"),
            Entry.call(java.util.zip.ZipFile.class, "close", "zipClose"),
            // A file closed under a thread still using it (#2206).
            Entry.call(java.io.RandomAccessFile.class, "read", "rafRead"),
            Entry.call(java.io.RandomAccessFile.class, "read", "rafRead", byte[].class),
            Entry.call(java.io.RandomAccessFile.class, "read", "rafRead", byte[].class, int.class, int.class),
            Entry.call(java.io.RandomAccessFile.class, "readFully", "rafReadFully", byte[].class),
            Entry.call(java.io.RandomAccessFile.class, "readFully", "rafReadFully", byte[].class, int.class, int.class),
            Entry.call(java.io.RandomAccessFile.class, "readInt", "rafReadInt"),
            Entry.call(java.io.RandomAccessFile.class, "readLong", "rafReadLong"),
            Entry.call(java.io.RandomAccessFile.class, "readUTF", "rafReadUTF"),
            Entry.call(java.io.RandomAccessFile.class, "write", "rafWrite", int.class),
            Entry.call(java.io.RandomAccessFile.class, "write", "rafWrite", byte[].class),
            Entry.call(java.io.RandomAccessFile.class, "write", "rafWrite", byte[].class, int.class, int.class),
            Entry.call(java.io.RandomAccessFile.class, "writeInt", "rafWriteInt", int.class),
            Entry.call(java.io.RandomAccessFile.class, "writeLong", "rafWriteLong", long.class),
            Entry.call(java.io.RandomAccessFile.class, "writeUTF", "rafWriteUTF", String.class),
            Entry.call(java.io.RandomAccessFile.class, "seek", "rafSeek", long.class),
            Entry.call(java.io.RandomAccessFile.class, "getFilePointer", "rafGetFilePointer"),
            Entry.call(java.io.RandomAccessFile.class, "length", "rafLength"),
            Entry.call(java.io.RandomAccessFile.class, "setLength", "rafSetLength", long.class),
            Entry.call(java.io.RandomAccessFile.class, "readBoolean", "rafReadBoolean"),
            Entry.call(java.io.RandomAccessFile.class, "readByte", "rafReadByte"),
            Entry.call(java.io.RandomAccessFile.class, "readUnsignedByte", "rafReadUnsignedByte"),
            Entry.call(java.io.RandomAccessFile.class, "readShort", "rafReadShort"),
            Entry.call(java.io.RandomAccessFile.class, "readUnsignedShort", "rafReadUnsignedShort"),
            Entry.call(java.io.RandomAccessFile.class, "readChar", "rafReadChar"),
            Entry.call(java.io.RandomAccessFile.class, "readFloat", "rafReadFloat"),
            Entry.call(java.io.RandomAccessFile.class, "readDouble", "rafReadDouble"),
            Entry.call(java.io.RandomAccessFile.class, "readLine", "rafReadLine"),
            Entry.call(java.io.RandomAccessFile.class, "skipBytes", "rafSkipBytes", int.class),
            Entry.call(java.io.RandomAccessFile.class, "writeBoolean", "rafWriteBoolean", boolean.class),
            Entry.call(java.io.RandomAccessFile.class, "writeByte", "rafWriteByte", int.class),
            Entry.call(java.io.RandomAccessFile.class, "writeShort", "rafWriteShort", int.class),
            Entry.call(java.io.RandomAccessFile.class, "writeChar", "rafWriteChar", int.class),
            Entry.call(java.io.RandomAccessFile.class, "writeFloat", "rafWriteFloat", float.class),
            Entry.call(java.io.RandomAccessFile.class, "writeDouble", "rafWriteDouble", double.class),
            Entry.call(java.io.RandomAccessFile.class, "writeBytes", "rafWriteBytes", String.class),
            Entry.call(java.io.RandomAccessFile.class, "writeChars", "rafWriteChars", String.class),
            Entry.call(java.io.RandomAccessFile.class, "close", "rafClose"),
            // A Scanner closed under a thread still reading it (#2206); final, so the class is the JDK's.
            Entry.call(java.util.Scanner.class, "next", "scannerNext"),
            Entry.call(java.util.Scanner.class, "hasNextLine", "scannerHasNextLine"),
            Entry.call(java.util.Scanner.class, "nextLine", "scannerNextLine"),
            Entry.call(java.util.Scanner.class, "hasNextInt", "scannerHasNextInt"),
            Entry.call(java.util.Scanner.class, "nextInt", "scannerNextInt"),
            Entry.call(java.util.Scanner.class, "hasNextLong", "scannerHasNextLong"),
            Entry.call(java.util.Scanner.class, "nextLong", "scannerNextLong"),
            Entry.call(java.util.Scanner.class, "close", "scannerClose"),
            // A Formatter closed under a thread still writing through it (#2206); final. Its format()
            // is the shared-instance table's, whose hook brackets it.
            Entry.call(Formatter.class, "flush", "formatterFlush"),
            Entry.call(Formatter.class, "out", "formatterOut"),
            Entry.call(Formatter.class, "locale", "formatterLocale"),
            Entry.call(Formatter.class, "toString", "formatterToString"),
            Entry.call(Formatter.class, "close", "formatterClose"));

    /**
     * The blocking I/O table (#2185): file, socket, HTTP, DNS and JDBC calls, each handed to
     * {@code BlockingIoUnderLockDetector} when the calling thread holds a lock.
     *
     * <p>The lock half was already woven: {@code HeldLocks} knows every woven monitor and
     * {@code Lock}. The hooks ask it first, so a call outside any lock costs one field read. The
     * stream rows are matched by assignability like every other row, so a call typed to
     * {@code FileInputStream} or {@code BufferedInputStream} reaches the {@code InputStream} hook,
     * and the hook records only a stream that is itself a file or socket stream.
     * {@code DriverManager.getConnection} is caller-sensitive and is not here.
     */
    private static final List<Entry> IO_ENTRIES = List.of(
            Entry.staticCall(java.nio.file.Files.class, "readString", "filesReadString",
                    java.nio.file.Path.class),
            Entry.staticCall(java.nio.file.Files.class, "readString", "filesReadString",
                    java.nio.file.Path.class, Charset.class),
            Entry.staticCall(java.nio.file.Files.class, "readAllBytes", "filesReadAllBytes",
                    java.nio.file.Path.class),
            Entry.staticCall(java.nio.file.Files.class, "readAllLines", "filesReadAllLines",
                    java.nio.file.Path.class),
            Entry.staticCall(java.nio.file.Files.class, "readAllLines", "filesReadAllLines",
                    java.nio.file.Path.class, Charset.class),
            Entry.staticCall(java.nio.file.Files.class, "write", "filesWrite",
                    java.nio.file.Path.class, byte[].class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "write", "filesWrite",
                    java.nio.file.Path.class, Iterable.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "write", "filesWrite",
                    java.nio.file.Path.class, Iterable.class, Charset.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "writeString", "filesWriteString",
                    java.nio.file.Path.class, CharSequence.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "writeString", "filesWriteString",
                    java.nio.file.Path.class, CharSequence.class, Charset.class, java.nio.file.OpenOption[].class),
            // With the reads and writes above, the check, copy and move that make a check-then-act on a path (#2034).
            Entry.staticCall(java.nio.file.Files.class, "exists", "filesExists",
                    java.nio.file.Path.class, java.nio.file.LinkOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "notExists", "filesNotExists",
                    java.nio.file.Path.class, java.nio.file.LinkOption[].class),
            Entry.call(java.io.File.class, "exists", "fileExists"),
            Entry.staticCall(java.nio.file.Files.class, "copy", "filesCopy",
                    java.io.InputStream.class, java.nio.file.Path.class, java.nio.file.CopyOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "copy", "filesCopy",
                    java.nio.file.Path.class, java.nio.file.Path.class, java.nio.file.CopyOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "copy", "filesCopy",
                    java.nio.file.Path.class, java.io.OutputStream.class),
            Entry.staticCall(java.nio.file.Files.class, "move", "filesMove",
                    java.nio.file.Path.class, java.nio.file.Path.class, java.nio.file.CopyOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "newOutputStream", "filesNewOutputStream",
                    java.nio.file.Path.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "newBufferedWriter", "filesNewBufferedWriter",
                    java.nio.file.Path.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "newBufferedWriter", "filesNewBufferedWriter",
                    java.nio.file.Path.class, Charset.class, java.nio.file.OpenOption[].class),
            // A stream read of a file counts where the stream is opened (#2238).
            Entry.staticCall(java.nio.file.Files.class, "newInputStream", "filesNewInputStream",
                    java.nio.file.Path.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.file.Files.class, "newBufferedReader", "filesNewBufferedReader",
                    java.nio.file.Path.class),
            Entry.staticCall(java.nio.file.Files.class, "newBufferedReader", "filesNewBufferedReader",
                    java.nio.file.Path.class, Charset.class),
            Entry.staticCall(java.nio.file.Files.class, "lines", "filesLines", java.nio.file.Path.class),
            Entry.staticCall(java.nio.file.Files.class, "lines", "filesLines",
                    java.nio.file.Path.class, Charset.class),
            Entry.staticCall(java.nio.channels.FileChannel.class, "open", "fileChannelOpen",
                    java.nio.file.Path.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.channels.FileChannel.class, "open", "fileChannelOpen",
                    java.nio.file.Path.class, Set.class, java.nio.file.attribute.FileAttribute[].class),
            Entry.staticCall(java.net.InetAddress.class, "getByName", "inetGetByName", String.class),
            Entry.staticCall(java.net.InetAddress.class, "getAllByName", "inetGetAllByName", String.class),
            Entry.staticCall(java.net.InetAddress.class, "getLocalHost", "inetGetLocalHost"),
            Entry.call(java.net.http.HttpClient.class, "send", "httpClientSend",
                    java.net.http.HttpRequest.class, java.net.http.HttpResponse.BodyHandler.class),
            Entry.call(java.net.Socket.class, "connect", "socketConnect", java.net.SocketAddress.class),
            Entry.call(java.net.Socket.class, "connect", "socketConnect",
                    java.net.SocketAddress.class, int.class),
            Entry.call(java.nio.channels.FileChannel.class, "read", "fileChannelRead", ByteBuffer.class),
            Entry.call(java.nio.channels.FileChannel.class, "read", "fileChannelRead", ByteBuffer[].class),
            Entry.call(java.nio.channels.FileChannel.class, "read", "fileChannelRead",
                    ByteBuffer[].class, int.class, int.class),
            Entry.call(java.nio.channels.FileChannel.class, "read", "fileChannelRead",
                    ByteBuffer.class, long.class),
            Entry.call(java.nio.channels.FileChannel.class, "write", "fileChannelWrite", ByteBuffer.class),
            Entry.call(java.nio.channels.FileChannel.class, "write", "fileChannelWrite", ByteBuffer[].class),
            Entry.call(java.nio.channels.FileChannel.class, "write", "fileChannelWrite",
                    ByteBuffer[].class, int.class, int.class),
            Entry.call(java.nio.channels.FileChannel.class, "write", "fileChannelWrite",
                    ByteBuffer.class, long.class),
            Entry.call(java.nio.channels.FileChannel.class, "force", "fileChannelForce", boolean.class),
            // Callbacks dispatched under a lock (#2184): a hook opens a frame only while a lock is
            // held and the target lies outside the dispatching class's nest.
            Entry.call(Runnable.class, "run", "callbackRun"),
            Entry.call(Callable.class, "call", "callbackCall"),
            Entry.call(Supplier.class, "get", "callbackGet"),
            Entry.call(Consumer.class, "accept", "callbackAccept", Object.class),
            Entry.call(BiConsumer.class, "accept", "callbackAccept", Object.class, Object.class),
            Entry.call(Function.class, "apply", "callbackApply", Object.class),
            Entry.call(BiFunction.class, "apply", "callbackApply", Object.class, Object.class),
            Entry.call(Predicate.class, "test", "callbackTest", Object.class),
            Entry.call(java.util.function.BiPredicate.class, "test", "callbackTest", Object.class, Object.class),
            // Mapped buffers (#2191): the map and its views carry the file region to the detector;
            // the accessors below record only for a buffer it tracks, and the cleaner is the unmap.
            Entry.call(java.nio.channels.FileChannel.class, "map", "fileChannelMap",
                    java.nio.channels.FileChannel.MapMode.class, long.class, long.class),
            Entry.call(java.nio.channels.FileChannel.class, "truncate", "fileChannelTruncate", long.class),
            Entry.call(ByteBuffer.class, "slice", "byteBufferSlice"),
            Entry.call(ByteBuffer.class, "slice", "byteBufferSlice", int.class, int.class),
            Entry.call(ByteBuffer.class, "duplicate", "byteBufferDuplicate"),
            Entry.call(ByteBuffer.class, "asReadOnlyBuffer", "byteBufferAsReadOnly"),
            Entry.call(java.nio.MappedByteBuffer.class, "slice", "mappedSlice"),
            Entry.call(java.nio.MappedByteBuffer.class, "slice", "mappedSlice", int.class, int.class),
            Entry.call(java.nio.MappedByteBuffer.class, "duplicate", "mappedDuplicate"),
            Entry.call(java.nio.MappedByteBuffer.class, "force", "mappedForce"),
            Entry.call(java.nio.MappedByteBuffer.class, "force", "mappedForce", int.class, int.class),
            Entry.call(ByteBuffer.class, "get", "bufferGet", int.class),
            Entry.call(ByteBuffer.class, "put", "bufferPut", int.class, byte.class),
            Entry.call(ByteBuffer.class, "getInt", "bufferGetInt", int.class),
            Entry.call(ByteBuffer.class, "putInt", "bufferPutInt", int.class, int.class),
            Entry.call(ByteBuffer.class, "getLong", "bufferGetLong", int.class),
            Entry.call(ByteBuffer.class, "putLong", "bufferPutLong", int.class, long.class),
            Entry.call(ByteBuffer.class, "getShort", "bufferGetShort"),
            Entry.call(ByteBuffer.class, "getShort", "bufferGetShort", int.class),
            Entry.call(ByteBuffer.class, "putShort", "bufferPutShort", short.class),
            Entry.call(ByteBuffer.class, "putShort", "bufferPutShort", int.class, short.class),
            Entry.call(ByteBuffer.class, "getChar", "bufferGetChar"),
            Entry.call(ByteBuffer.class, "getChar", "bufferGetChar", int.class),
            Entry.call(ByteBuffer.class, "putChar", "bufferPutChar", char.class),
            Entry.call(ByteBuffer.class, "putChar", "bufferPutChar", int.class, char.class),
            Entry.call(ByteBuffer.class, "getFloat", "bufferGetFloat"),
            Entry.call(ByteBuffer.class, "getFloat", "bufferGetFloat", int.class),
            Entry.call(ByteBuffer.class, "putFloat", "bufferPutFloat", float.class),
            Entry.call(ByteBuffer.class, "putFloat", "bufferPutFloat", int.class, float.class),
            Entry.call(ByteBuffer.class, "getDouble", "bufferGetDouble"),
            Entry.call(ByteBuffer.class, "getDouble", "bufferGetDouble", int.class),
            Entry.call(ByteBuffer.class, "putDouble", "bufferPutDouble", double.class),
            Entry.call(ByteBuffer.class, "putDouble", "bufferPutDouble", int.class, double.class),
            Entry.call(sun.misc.Unsafe.class, "invokeCleaner", "unsafeInvokeCleaner", ByteBuffer.class),
            // Asynchronous channels (#2190): each submission is recorded before the call; its
            // completion through a handler the hook wraps, or a returned future swept once done.
            Entry.call(java.nio.channels.AsynchronousByteChannel.class, "read", "asyncRead", ByteBuffer.class),
            Entry.call(java.nio.channels.AsynchronousByteChannel.class, "read", "asyncRead",
                    ByteBuffer.class, Object.class, java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousByteChannel.class, "write", "asyncWrite", ByteBuffer.class),
            Entry.call(java.nio.channels.AsynchronousByteChannel.class, "write", "asyncWrite",
                    ByteBuffer.class, Object.class, java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousSocketChannel.class, "read", "asyncRead",
                    ByteBuffer.class, long.class, TimeUnit.class, Object.class,
                    java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousSocketChannel.class, "read", "asyncRead",
                    ByteBuffer[].class, int.class, int.class, long.class, TimeUnit.class, Object.class,
                    java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousSocketChannel.class, "write", "asyncWrite",
                    ByteBuffer.class, long.class, TimeUnit.class, Object.class,
                    java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousSocketChannel.class, "write", "asyncWrite",
                    ByteBuffer[].class, int.class, int.class, long.class, TimeUnit.class, Object.class,
                    java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "read", "asyncFileRead",
                    ByteBuffer.class, long.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "read", "asyncFileRead",
                    ByteBuffer.class, long.class, Object.class, java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "write", "asyncFileWrite",
                    ByteBuffer.class, long.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "write", "asyncFileWrite",
                    ByteBuffer.class, long.class, Object.class, java.nio.channels.CompletionHandler.class),
            Entry.staticCall(java.nio.channels.AsynchronousChannelGroup.class, "withFixedThreadPool",
                    "groupWithFixedThreadPool", int.class, ThreadFactory.class),
            Entry.staticCall(java.nio.channels.AsynchronousChannelGroup.class, "withCachedThreadPool",
                    "groupWithCachedThreadPool", ExecutorService.class, int.class),
            Entry.staticCall(java.nio.channels.AsynchronousChannelGroup.class, "withThreadPool",
                    "groupWithThreadPool", ExecutorService.class),
            // Selectors (#2189): a selection and a key-set read are recorded before the call; an
            // open, a registration, an interest change and a wakeup after it.
            Entry.staticCall(java.nio.channels.Selector.class, "open", "selectorOpen"),
            Entry.call(java.nio.channels.Selector.class, "select", "selectorSelect"),
            Entry.call(java.nio.channels.Selector.class, "select", "selectorSelect", long.class),
            Entry.call(java.nio.channels.Selector.class, "select", "selectorSelect",
                    Consumer.class),
            Entry.call(java.nio.channels.Selector.class, "select", "selectorSelect",
                    Consumer.class, long.class),
            Entry.call(java.nio.channels.Selector.class, "selectNow", "selectorSelectNow"),
            Entry.call(java.nio.channels.Selector.class, "selectedKeys", "selectorSelectedKeys"),
            Entry.call(java.nio.channels.Selector.class, "selectNow", "selectorSelectNow",
                    Consumer.class),
            Entry.call(java.nio.channels.Selector.class, "keys", "selectorKeys"),
            Entry.call(java.nio.channels.Selector.class, "wakeup", "selectorWakeup"),
            Entry.call(java.nio.channels.SelectableChannel.class, "register", "channelRegister",
                    java.nio.channels.Selector.class, int.class),
            Entry.call(java.nio.channels.SelectableChannel.class, "register", "channelRegister",
                    java.nio.channels.Selector.class, int.class, Object.class),
            Entry.call(java.nio.channels.SelectionKey.class, "interestOps", "keyInterestOps", int.class),
            Entry.call(java.nio.channels.SelectionKey.class, "interestOpsOr", "keyInterestOpsOr", int.class),
            Entry.call(java.nio.channels.SelectionKey.class, "interestOpsAnd", "keyInterestOpsAnd", int.class),
            // File locks (#2188): the attempt with its range, then the lock the call returned. The
            // file comes from the channel's own path field (sun.nio.ch is opened for it) or, for an
            // asynchronous channel, from the woven open that made it.
            Entry.call(java.nio.channels.FileChannel.class, "lock", "fileChannelLock"),
            Entry.call(java.nio.channels.FileChannel.class, "lock", "fileChannelLock",
                    long.class, long.class, boolean.class),
            Entry.call(java.nio.channels.FileChannel.class, "tryLock", "fileChannelTryLock"),
            Entry.call(java.nio.channels.FileChannel.class, "tryLock", "fileChannelTryLock",
                    long.class, long.class, boolean.class),
            Entry.staticCall(java.nio.channels.AsynchronousFileChannel.class, "open", "asyncFileChannelOpen",
                    java.nio.file.Path.class, java.nio.file.OpenOption[].class),
            Entry.staticCall(java.nio.channels.AsynchronousFileChannel.class, "open", "asyncFileChannelOpen",
                    java.nio.file.Path.class, Set.class, ExecutorService.class,
                    java.nio.file.attribute.FileAttribute[].class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "lock", "asyncFileChannelLock"),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "lock", "asyncFileChannelLock",
                    long.class, long.class, boolean.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "lock", "asyncFileChannelLock",
                    Object.class, java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "lock", "asyncFileChannelLock",
                    long.class, long.class, boolean.class, Object.class,
                    java.nio.channels.CompletionHandler.class),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "tryLock", "asyncFileChannelTryLock"),
            Entry.call(java.nio.channels.AsynchronousFileChannel.class, "tryLock", "asyncFileChannelTryLock",
                    long.class, long.class, boolean.class),
            Entry.call(java.io.InputStream.class, "read", "streamRead"),
            Entry.call(java.io.InputStream.class, "read", "streamRead", byte[].class),
            Entry.call(java.io.InputStream.class, "read", "streamRead", byte[].class, int.class, int.class),
            Entry.call(java.io.InputStream.class, "readAllBytes", "streamReadAllBytes"),
            Entry.call(java.io.InputStream.class, "readNBytes", "streamReadNBytes", int.class),
            Entry.call(java.io.InputStream.class, "readNBytes", "streamReadNBytes",
                    byte[].class, int.class, int.class),
            Entry.call(java.io.OutputStream.class, "write", "streamWrite", int.class),
            Entry.call(java.io.OutputStream.class, "write", "streamWrite", byte[].class),
            Entry.call(java.io.OutputStream.class, "write", "streamWrite",
                    byte[].class, int.class, int.class),
            Entry.call(java.io.OutputStream.class, "flush", "streamFlush"),
            Entry.call(javax.sql.DataSource.class, "getConnection", "dataSourceGetConnection"),
            Entry.call(javax.sql.DataSource.class, "getConnection", "dataSourceGetConnection",
                    String.class, String.class),
            Entry.call(java.sql.Statement.class, "execute", "statementExecute", String.class),
            Entry.call(java.sql.Statement.class, "execute", "statementExecute", String.class, int.class),
            Entry.call(java.sql.Statement.class, "execute", "statementExecute", String.class, int[].class),
            Entry.call(java.sql.Statement.class, "execute", "statementExecute", String.class, String[].class),
            Entry.call(java.sql.Statement.class, "executeQuery", "statementExecuteQuery", String.class),
            Entry.call(java.sql.Statement.class, "executeUpdate", "statementExecuteUpdate", String.class),
            Entry.call(java.sql.Statement.class, "executeUpdate", "statementExecuteUpdate",
                    String.class, int.class),
            Entry.call(java.sql.Statement.class, "executeUpdate", "statementExecuteUpdate",
                    String.class, int[].class),
            Entry.call(java.sql.Statement.class, "executeUpdate", "statementExecuteUpdate",
                    String.class, String[].class),
            Entry.call(java.sql.Statement.class, "executeLargeUpdate", "statementExecuteLargeUpdate",
                    String.class),
            Entry.call(java.sql.Statement.class, "executeLargeUpdate", "statementExecuteLargeUpdate",
                    String.class, int.class),
            Entry.call(java.sql.Statement.class, "executeLargeUpdate", "statementExecuteLargeUpdate",
                    String.class, int[].class),
            Entry.call(java.sql.Statement.class, "executeLargeUpdate", "statementExecuteLargeUpdate",
                    String.class, String[].class),
            Entry.call(java.sql.Statement.class, "executeBatch", "statementExecuteBatch"),
            Entry.call(java.sql.Statement.class, "executeLargeBatch", "statementExecuteLargeBatch"),
            Entry.call(java.sql.PreparedStatement.class, "execute", "preparedExecute"),
            Entry.call(java.sql.PreparedStatement.class, "executeQuery", "preparedExecuteQuery"),
            Entry.call(java.sql.PreparedStatement.class, "executeUpdate", "preparedExecuteUpdate"),
            Entry.call(java.sql.PreparedStatement.class, "executeLargeUpdate", "preparedExecuteLargeUpdate"));

    /**
     * The thread table: {@link Thread#start()}, {@link Thread#join()}, {@link Thread#isAlive()}
     * and {@link Thread#setDaemon(boolean)}, the two other ways to start a thread,
     * {@link Thread.Builder#start(Runnable)} and {@link Thread#startVirtualThread(Runnable)}, and
     * the builder calls that decide and construct, {@link Thread.Builder.OfPlatform#daemon},
     * {@link Thread.Builder#unstarted(Runnable)} and {@link Thread.Builder#factory()}, and
     * {@link java.util.concurrent.ThreadFactory#newThread(Runnable)}.
     *
     * <p>Every {@code join} overload is {@code final} on {@code Thread}, and so is
     * {@code isAlive}, so the call site names the method whatever type it was compiled against.
     * The joins exist for the happens-before model: a returned join orders the finished thread
     * before the joiner, and an {@code isAlive} that returned {@code false}, or a {@code getState}
     * that returned {@code TERMINATED}, does the same for a parent that polls instead of joining (#834). {@code Thread.Builder} is sealed to the JDK's
     * two builders, whose {@code start} is {@code unstarted} followed by {@code start}, which is
     * what the hook does in between (#834). A platform builder applies its {@code daemon}
     * decision inside {@code unstarted}, where nothing is woven, so the hooks carry a woven
     * decision from the builder to the thread themselves (#737); every builder method returns the
     * builder, so the substitutions return what the call returned. A builder's factory makes its
     * threads inside the JDK too, so the factory a woven {@code factory()} returns is remembered,
     * and a woven {@code newThread} on it marks the thread it made as a woven {@code unstarted}
     * does (#856); a {@code newThread} on any other factory is only performed. The threads a woven
     * {@code new Thread} constructs are marked by {@link ThreadConstructionWeaver}, which travels
     * with this table.
     */
    private static final List<Entry> THREAD_ENTRIES = List.of(
            Entry.call(Thread.class, "start", "threadStart"),
            Entry.call(Thread.class, "join", "threadJoin"),
            Entry.call(Thread.class, "join", "threadJoin", long.class),
            Entry.call(Thread.class, "join", "threadJoin", long.class, int.class),
            Entry.call(Thread.class, "join", "threadJoin", Duration.class),
            Entry.call(Thread.class, "isAlive", "threadIsAlive"),
            Entry.call(Thread.class, "getState", "threadGetState"),
            Entry.call(Thread.class, "interrupt", "threadInterrupt"),
            Entry.call(Thread.class, "isInterrupted", "threadIsInterrupted"),
            Entry.call(ThreadGroup.class, "interrupt", "threadGroupInterrupt"),
            Entry.call(Thread.Builder.class, "start", "threadBuilderStart", Runnable.class),
            Entry.staticCall(Thread.class, "startVirtualThread", "threadStartVirtual",
                    Runnable.class),
            Entry.call(Thread.class, "setDaemon", "threadSetDaemon", boolean.class),
            Entry.call(Thread.Builder.OfPlatform.class, "daemon", "threadBuilderDaemon",
                    boolean.class),
            Entry.call(Thread.Builder.OfPlatform.class, "daemon", "threadBuilderDaemon"),
            Entry.call(Thread.Builder.class, "unstarted", "threadBuilderUnstarted",
                    Runnable.class),
            Entry.call(Thread.Builder.class, "factory", "threadBuilderFactory"),
            Entry.call(ThreadFactory.class, "newThread",
                    "threadFactoryNewThread", Runnable.class));

    /**
     * One resolved rewrite: the call shape to match and the hook invocation that replaces it.
     *
     * <p>{@code callSiteDescriptor} is the hook's descriptor with the receiver parameter removed,
     * which is exactly the descriptor the original instruction must carry: matching on it makes
     * the return types equal by construction, so the value the hook leaves on the stack is the
     * value the following bytecode was verified against.
     */
    private record Target(String methodName, String callSiteDescriptor,
                          TypeDescription receiverType, String hookOwnerInternalName,
                          String hookMethodName, String hookDescriptor, boolean isStatic,
                          @org.jspecify.annotations.Nullable String synchronizedHookName,
                          @org.jspecify.annotations.Nullable String synchronizedHookDescriptor,
                          @org.jspecify.annotations.Nullable String discardHookName,
                          @org.jspecify.annotations.Nullable String discardHookDescriptor,
                          @org.jspecify.annotations.Nullable String testedHookName,
                          @org.jspecify.annotations.Nullable String testedHookDescriptor,
                          @org.jspecify.annotations.Nullable String loopBackEdgeHookName,
                          @org.jspecify.annotations.Nullable String waitReturnedHookName,
                          @org.jspecify.annotations.Nullable String placedHookDescriptor,
                          @org.jspecify.annotations.Nullable String castTo) {

        /** {@return whether the ordinary hook takes the place of the call as its last argument (#1828)} */
        boolean placesTheCall() {
            return placedHookDescriptor != null && discardHookName == null;
        }

        /** {@return whether the discarded-result hook takes the place of the call as its last argument (#1828)} */
        boolean placesTheDiscard() {
            return placedHookDescriptor != null && discardHookName != null;
        }

        /** {@return whether a loop around this target's call site gets a back-edge hook} */
        boolean hasLoopBackEdgeHook() {
            return loopBackEdgeHookName != null;
        }

        /** {@return whether the hook, one for a queue's {@code poll()}, has a twin for a result used untested (#1278)} */
        boolean hasUncheckedTwin() {
            return "queuePoll".equals(hookMethodName) || "poll".equals(hookMethodName);
        }

        /** {@return whether this target has a variant for use inside a synchronized method} */
        boolean hasSynchronizedVariant() {
            return synchronizedHookName != null;
        }

        /** {@return whether this target has a hook for a result the call site discards} */
        boolean hasDiscardVariant() {
            return discardHookName != null;
        }

        /** {@return whether this target has a hook for a result the call site tests at once} */
        boolean hasTestedVariant() {
            return testedHookName != null;
        }
    }

    private static List<Target> targets(List<Entry> entries, Class<?> hooks) {
        List<Target> targets = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            Method hook = hookMethod(hooks, entry);
            Type hookType = Type.getType(hook);
            Type[] hookArguments = hookType.getArgumentTypes();
            // A virtual hook takes the receiver as its first parameter and the call site does
            // not, so the call-site descriptor is the hook's with that parameter removed. A
            // static hook has no receiver, so the two descriptors are the same.
            Type[] callSiteArguments;
            if (entry.isStatic()) {
                callSiteArguments = hookArguments;
            } else {
                callSiteArguments = new Type[hookArguments.length - 1];
                System.arraycopy(hookArguments, 1, callSiteArguments, 0, callSiteArguments.length);
            }
            Method narrowed = entry.narrowed();
            targets.add(new Target(
                    entry.method(),
                    narrowed != null ? Type.getMethodDescriptor(narrowed)
                            : Type.getMethodDescriptor(hookType.getReturnType(), callSiteArguments),
                    TypeDescription.ForLoadedType.of(entry.owner()),
                    Type.getInternalName(hooks),
                    hook.getName(),
                    hookType.getDescriptor(),
                    entry.isStatic(),
                    entry.synchronizedHook(),
                    synchronizedDescriptorFor(hooks, entry),
                    entry.resultDiscardedHook(),
                    discardDescriptorFor(hooks, entry, hook),
                    entry.resultTestedHook(),
                    testedDescriptorFor(hooks, entry, hook),
                    loopBackEdgeHookFor(hooks, entry),
                    waitReturnedHookFor(hooks, entry),
                    placedDescriptorFor(hooks, entry, hook),
                    narrowed != null && narrowed.getReturnType() != hook.getReturnType()
                            ? Type.getInternalName(narrowed.getReturnType()) : null));
        }
        return targets;
    }

    /**
     * {@return the descriptor of the entry's synchronized-method variant, or {@code null}}
     *
     * <p>Resolved here rather than assumed, for the same reason {@code hookMethod} resolves the
     * ordinary hook: a name that does not exist on the hooks class is a version skew between the
     * agent and the library, and it should fail while the table is being built rather than
     * produce an invocation of a method that is not there.
     */
    private static @org.jspecify.annotations.Nullable String synchronizedDescriptorFor(
            Class<?> hooks, Entry entry) {
        // Held in a local rather than re-read. Two calls to the accessor are two reads to a
        // static analyser, and it cannot know the second returns what the first did, so the
        // guard above proves nothing about the use below.
        String hookName = entry.synchronizedHook();
        if (hookName == null) {
            return null;
        }
        // The ordinary hook's parameters, receiver first for a virtual call (#796), then the monitor.
        int receiver = entry.isStatic() ? 0 : 1;
        Class<?>[] signature = new Class<?>[receiver + entry.parameters().length + 1];
        if (receiver == 1) {
            signature[0] = entry.declaredBy();
        }
        System.arraycopy(entry.parameters(), 0, signature, receiver, entry.parameters().length);
        signature[signature.length - 1] = Object.class;
        try {
            return Type.getType(hooks.getMethod(hookName, signature)).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no synchronized-method hook " + hooks.getName() + "." + hookName
                            + " for " + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the descriptor of the entry's discarded-result hook, or {@code null}}
     *
     * <p>The hook takes exactly the value the ordinary hook leaves on the stack and returns
     * nothing, so it consumes what the {@code POP} it replaces would have consumed. Checked here
     * rather than trusted, for the reason the other two resolutions are: a missing or mis-shaped
     * hook is a version skew between the agent and the library, and it has to fail while the
     * table is built rather than emit a call to a method that is not there or a class that will
     * not verify.
     *
     * @param hooks the hooks class the table resolves against
     * @param entry the entry, whose {@code resultDiscardedHook} may be unset
     * @param hook  the entry's ordinary hook, whose return type is what gets discarded
     */
    private static @org.jspecify.annotations.Nullable String discardDescriptorFor(
            Class<?> hooks, Entry entry, Method hook) {
        String hookName = entry.resultDiscardedHook();
        if (hookName == null) {
            return null;
        }
        Class<?> discarded = hook.getReturnType();
        if (discarded == void.class || discarded == long.class || discarded == double.class) {
            // A void call leaves nothing to pop, and a long or double is popped by POP2. Either
            // would need a different instruction than the one this lookahead watches for.
            throw new IllegalStateException(
                    "whenResultDiscarded on " + entry.declaredBy().getName() + "." + entry.method()
                            + " needs a category-1 result, not " + discarded.getName());
        }
        try {
            Method discard = hooks.getMethod(hookName, discarded);
            if (discard.getReturnType() != void.class) {
                throw new IllegalStateException(
                        "discarded-result hook " + hooks.getName() + "." + hookName
                                + " must return void: it stands in for a POP");
            }
            return Type.getType(discard).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no discarded-result hook " + hooks.getName() + "." + hookName + "("
                            + discarded.getName() + ") for " + entry.declaredBy().getName() + "."
                            + entry.method() + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the descriptor of the entry's tested-result hook, or {@code null}}
     *
     * <p>The hook takes the {@code boolean} the call left and returns it, so the {@code IFEQ} or
     * {@code IFNE} after it consumes what it would have. Checked here for the reason the discard
     * hook is: a missing or mis-shaped hook is a version skew that must fail while the table is
     * built, not as a {@code VerifyError} in a woven class.
     *
     * @param hooks the hooks class the table resolves against
     * @param entry the entry, whose {@code resultTestedHook} may be unset
     * @param hook  the entry's ordinary hook, which must return {@code boolean}
     */
    private static @org.jspecify.annotations.Nullable String testedDescriptorFor(
            Class<?> hooks, Entry entry, Method hook) {
        String hookName = entry.resultTestedHook();
        if (hookName == null) {
            return null;
        }
        if (hook.getReturnType() != boolean.class) {
            throw new IllegalStateException(
                    "whenResultTested on " + entry.declaredBy().getName() + "." + entry.method()
                            + " needs a boolean result, not " + hook.getReturnType().getName());
        }
        try {
            Method tested = hooks.getMethod(hookName, boolean.class);
            if (tested.getReturnType() != boolean.class) {
                throw new IllegalStateException(
                        "tested-result hook " + hooks.getName() + "." + hookName
                                + " must return the boolean it is given");
            }
            return Type.getType(tested).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no tested-result hook " + hooks.getName() + "." + hookName + "(boolean) for "
                            + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the entry's loop back-edge hook name, or {@code null}}
     *
     * <p>Resolved for the reason the other variants are. The weaver emits it with the descriptor
     * {@code ()V} in front of a jump, so anything else on the hooks class under that name is a
     * version skew that has to fail here rather than as a {@code VerifyError} in a woven class.
     */
    private static @org.jspecify.annotations.Nullable String loopBackEdgeHookFor(
            Class<?> hooks, Entry entry) {
        String hookName = entry.loopBackEdgeHook();
        if (hookName == null) {
            return null;
        }
        try {
            Method backEdge = hooks.getMethod(hookName);
            if (backEdge.getReturnType() != void.class
                    || !java.lang.reflect.Modifier.isStatic(backEdge.getModifiers())) {
                throw new IllegalStateException(
                        "loop back-edge hook " + hooks.getName() + "." + hookName
                                + " must be static and return void: it stands in front of a jump");
            }
            return hookName;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no loop back-edge hook " + hooks.getName() + "." + hookName + "() for "
                            + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    /** The hook a marked loop's enclosed wait calls once it returns (#1555). */
    private static final String WAIT_RETURNED_HOOK = "loopWaitReturned";

    /**
     * {@return the name of the hook a wait a marked loop encloses calls once it returns, or
     * {@code null} when the entry has no loop hook or the library has no such method} (#1555)
     *
     * <p>Optional, unlike the back-edge hook: a library without it only loses the confirmation of
     * a loop left past its back-edge, which the back-edge alone already gave up, so the weave goes
     * on without the call rather than refusing the table.
     */
    private static @org.jspecify.annotations.Nullable String waitReturnedHookFor(Class<?> hooks, Entry entry) {
        if (entry.loopBackEdgeHook() == null) {
            return null;
        }
        try {
            Method returned = hooks.getMethod(WAIT_RETURNED_HOOK);
            return returned.getReturnType() == void.class
                    && java.lang.reflect.Modifier.isStatic(returned.getModifiers()) ? WAIT_RETURNED_HOOK : null;
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * {@return the descriptor of the hook overload that takes the place of the call, or {@code null}}
     *
     * <p>The overload is the discarded-result hook's when the entry has one, else the ordinary
     * hook's, with one {@code String} more. Checked here for the reason the other variants are.
     *
     * @param hooks the hooks class the table resolves against
     * @param entry the entry, which may not ask for a place
     * @param hook  the entry's ordinary hook
     */
    private static @org.jspecify.annotations.Nullable String placedDescriptorFor(
            Class<?> hooks, Entry entry, Method hook) {
        if (!entry.namesItsPlace()) {
            return null;
        }
        if (entry.synchronizedHook() != null || entry.loopBackEdgeHook() != null) {
            // Each of these emits its own shape of call, which has no room for the place.
            throw new IllegalStateException("namingItsPlace on " + entry.declaredBy().getName() + "."
                    + entry.method() + " does not go with a synchronized or a loop variant");
        }
        String discard = entry.resultDiscardedHook();
        String name = discard == null ? hook.getName() : discard;
        Class<?>[] plain = discard == null ? hook.getParameterTypes() : new Class<?>[] {hook.getReturnType()};
        Class<?>[] signature = java.util.Arrays.copyOf(plain, plain.length + 1);
        signature[plain.length] = String.class;
        try {
            Method placed = hooks.getMethod(name, signature);
            Class<?> expected = discard == null ? hook.getReturnType() : void.class;
            if (placed.getReturnType() != expected) {
                throw new IllegalStateException("placed hook " + hooks.getName() + "." + name
                        + " must return " + expected.getName() + ", as the hook it stands in for");
            }
            return Type.getType(placed).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no hook " + hooks.getName() + "." + name + " taking the place of the call for "
                            + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    private static Method hookMethod(Class<?> hooks, Entry entry) {
        // A virtual hook takes the receiver first; a static one takes only the call's own
        // arguments, because there is no receiver to hand over.
        Class<?>[] signature;
        if (entry.isStatic()) {
            signature = entry.parameters().clone();
        } else {
            signature = new Class<?>[entry.parameters().length + 1];
            signature[0] = entry.declaredBy();
            System.arraycopy(entry.parameters(), 0, signature, 1, entry.parameters().length);
        }
        try {
            return hooks.getMethod(entry.hook(), signature);
        } catch (NoSuchMethodException e) {
            // The table and the hook class are compiled together and pinned by a test; reaching
            // this means the two were shipped out of step, and weaving with a half-built table
            // would be worse than telling the user which entry is missing.
            throw new IllegalStateException(
                    "no hook " + entry.hook() + " for " + entry.declaredBy().getName()
                            + "." + entry.method() + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the collection substitutions, as one visitor over the whole table}
     *
     * @param hooks the class holding the hook methods, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> substitutions(Class<?> hooks) {
        return List.of(new SubstitutionWrapper(targets(ENTRIES, hooks), true));
    }

    /**
     * {@return the lock substitutions, in table order}
     *
     * <p>Feeds the same per-thread lockset that woven {@code MONITORENTER} instructions feed, so a
     * field or collection guarded by a {@code ReentrantLock} stops reading as unguarded.
     *
     * @param lockHooks the class holding the lock hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> lockSubstitutions(Class<?> lockHooks) {
        return List.of(new SubstitutionWrapper(targets(LOCK_ENTRIES, lockHooks)));
    }

    /**
     * {@return the shared-instance substitutions, in table order}
     *
     * @param sharedHooks the class holding the shared-instance hooks, resolved in the weaving
     *                    class loader
     */
    static List<AsmVisitorWrapper> sharedInstanceSubstitutions(Class<?> sharedHooks) {
        return List.of(new SubstitutionWrapper(targets(SHARED_INSTANCE_ENTRIES, sharedHooks)));
    }

    /**
     * {@return the coordination-primitive substitutions, in table order}
     *
     * @param concurrencyHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> concurrencySubstitutions(Class<?> concurrencyHooks) {
        return List.of(new SubstitutionWrapper(targets(CONCURRENCY_ENTRIES, concurrencyHooks)));
    }

    /**
     * {@return the static-call substitutions, in table order}
     *
     * @param staticHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> staticSubstitutions(Class<?> staticHooks) {
        return List.of(new SubstitutionWrapper(targets(STATIC_ENTRIES, staticHooks)));
    }

    /**
     * {@return the explicit-GC substitution}
     *
     * <p>Separate from {@link #staticSubstitutions} because the hook classes are one per concern
     * rather than one per invocation kind: a sleep means nothing until the lockset is consulted,
     * and a collection means the same thing wherever it was called from.
     *
     * @param gcHooks the class holding the hook, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> gcSubstitutions(Class<?> gcHooks) {
        return List.of(new SubstitutionWrapper(targets(GC_ENTRIES, gcHooks)));
    }

    /**
     * {@return the wait/notify substitutions}
     *
     * @param monitorHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> monitorSubstitutions(Class<?> monitorHooks) {
        return List.of(new SubstitutionWrapper(targets(MONITOR_ENTRIES, monitorHooks)));
    }

    /**
     * {@return the waits a controlled schedule needs when the monitor table is not woven}
     *
     * @param monitorHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> waitSubstitutions(Class<?> monitorHooks) {
        return List.of(new SubstitutionWrapper(targets(WAIT_ENTRIES, monitorHooks)));
    }

    /**
     * {@return the thread start/daemon substitutions, and the marking of threads a woven class
     * constructs, which gives a missing daemon decision its meaning (#737)}
     *
     * @param threadHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> threadSubstitutions(Class<?> threadHooks) {
        return List.of(new SubstitutionWrapper(targets(THREAD_ENTRIES, threadHooks)),
                ThreadConstructionWeaver.of(threadHooks));
    }

    /** {@return the hook class name the substituted thread calls land in} */
    static String threadHooksClassName() {
        return THREAD_HOOKS;
    }

    /** {@return the hook class name the substituted wait/notify calls land in} */
    static String monitorHooksClassName() {
        return MONITOR_HOOKS;
    }

    /** {@return the hook class name the substituted collection calls land in} */
    static String hooksClassName() {
        return HOOKS;
    }

    /** {@return the hook class name the substituted lock calls land in} */
    static String lockHooksClassName() {
        return LOCK_HOOKS;
    }

    /** {@return the hook class name the substituted shared-instance calls land in} */
    static String sharedHooksClassName() {
        return SHARED_HOOKS;
    }

    /** {@return the hook class name the substituted coordination calls land in} */
    static String concurrencyHooksClassName() {
        return CONCURRENCY_HOOKS;
    }

    /** {@return the hook class name the substituted static calls land in} */
    static String staticHooksClassName() {
        return STATIC_HOOKS;
    }

    /**
     * {@return the blocking I/O substitutions (#2185), and the bracketing of the constructors that open a file (#2238)}
     *
     * @param ioHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> ioSubstitutions(Class<?> ioHooks) {
        return List.of(new SubstitutionWrapper(targets(IO_ENTRIES, ioHooks)), FileOpenWeaver.of(ioHooks));
    }

    /**
     * {@return the zip operation and close substitutions (#2180)}
     *
     * @param closeHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> closeSubstitutions(Class<?> closeHooks) {
        return List.of(new SubstitutionWrapper(targets(CLOSE_ENTRIES, closeHooks)));
    }

    /** {@return the hook class name the calls {@link FutureTaskDoneWeaver} weaves land in} */
    static String futureTaskHooksClassName() {
        return FUTURE_TASK_HOOKS;
    }

    /** {@return the hook class name the forks and joins land in} */
    static String forkJoinHooksClassName() {
        return FORK_JOIN_HOOKS;
    }

    /**
     * {@return the fork/join substitutions, as one visitor over the whole table}
     *
     * @param forkJoinHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> forkJoinSubstitutions(Class<?> forkJoinHooks) {
        return List.of(new SubstitutionWrapper(targets(FORK_JOIN_ENTRIES, forkJoinHooks)));
    }

    /** {@return the hook class name the calls that {@code Headers} declares itself land in} */
    static String httpHeadersHooksClassName() {
        return HTTP_HEADERS_HOOKS;
    }

    /**
     * {@return the substitutions of what {@code Headers} declares itself (#2309), none where the JDK lacks it}
     *
     * @param httpHeadersHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> httpHeadersSubstitutions(Class<?> httpHeadersHooks) {
        return HTTP_HEADERS_ENTRIES.isEmpty() ? List.of()
                : List.of(new SubstitutionWrapper(targets(HTTP_HEADERS_ENTRIES, httpHeadersHooks)));
    }

    /** {@return the hook class name the substituted zip operations and closes land in} */
    static String closeHooksClassName() {
        return CLOSE_HOOKS;
    }

    /** {@return the hook class name the substituted blocking I/O calls land in} */
    static String ioHooksClassName() {
        return IO_HOOKS;
    }

    /** {@return the hook class name the substituted System.gc() calls land in} */
    static String gcHooksClassName() {
        return GC_HOOKS;
    }

    /**
     * Methods that directly or indirectly invoke {@code Object.wait}, keyed as
     * {@code "ownerInternalName.nameDescriptor"}, so that a loop around a call into one of them
     * is recognised as a loop around a wait (#707).
     *
     * <p>Within one class the answer is exact: the monitor wrapper buffers every method before
     * emitting any of it, so a helper declared after its caller is still resolved. Across classes
     * it is best-effort in one direction only. An entry is added when the class that declares the
     * helper is woven, which helps callers woven afterwards and cannot help one woven before. The
     * name at the call site no longer decides it: {@link #WAITING_OWNERS_BY_SIGNATURE} resolves a
     * helper reached through a supertype or an interface (#709). What is left is weave order, and
     * it is silent: the loop goes unmarked, the wait reads as an {@code if}, and a correct bounded
     * poll can be reported. That is why {@code MISSED_SIGNAL} stays {@code PROMPT}.
     *
     * <p>It is never cleared, which is what lets it outlive one class's weave. It holds one string
     * per waiting method of every class woven in this JVM, so it grows with classes woven rather
     * than with anything a test does.
     */
    private static final Set<String> KNOWN_WAITING_METHODS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The same methods indexed by { name + descriptor} alone, to the internal names of the
     * classes that declare them, so a call site can be matched against a type it is related to
     * rather than only the one it names (#709).
     *
     * <p>A call site carries the declared type, which is not where the wait has to be. A helper
     * inherited from a supertype is called under the subtype's name, and one reached through an
     * interface under the interface's, where no body exists at all. Both are resolved by asking
     * whether either type is assignable to the other, which covers the two directions with one
     * question. It stays a question about one signature: a sibling method on the same class that
     * does not wait is not made to wait by this.
     *
     * <p>Bounded like its sibling, by the waiting methods of the classes woven in this JVM.
     */
    private static final Map<String, Set<String>> WAITING_OWNERS_BY_SIGNATURE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@return whether a call site reaches a method already known to wait}
     *
     * <p>The exact name first, which is the common case and costs a set lookup. Failing that, the
     * same signature declared on a type related to the one the call site names (#709): a helper
     * inherited from a supertype is called under the subtype's name, and one reached through an
     * interface under a name with no body behind it at all. Asking whether either type is
     * assignable to the other answers both directions with one question.
     *
     * <p>Asked from two places that must agree: the buffering pass, which decides whether a
     * method waits and so whether its own callers do, and the emitting pass, which decides
     * whether a call is the one a loop is closing around. A rule applied in only one of them
     * would register a helper nobody marks, or mark a loop around a helper nobody registered.
     *
     * <p>{@code java.lang.Object} is excluded as the call site's type because every class is
     * assignable to it, so a single woven {@code toString} that happened to wait would make every
     * {@code Object.toString()} call read as a wait. A mark on a loop with no wait in it is not
     * harmless: the hook would attribute a back-edge to whatever that thread waited on last, and
     * spare a report that should have been made.
     *
     * @param owner     the internal name written at the call site
     * @param signature the callee's name and descriptor
     * @param typePool  the pool the weaving pass resolves types through
     * @param related   the per-class cache of assignability answers
     */
    private static boolean reachesWaitingMethod(String owner, String signature,
                                                TypePool typePool,
                                                Map<String, Boolean> related) {
        if (KNOWN_WAITING_METHODS.contains(owner + "." + signature)) {
            return true;
        }
        if (owner.isEmpty() || "java/lang/Object".equals(owner) || owner.charAt(0) == '[') {
            return false;
        }
        Set<String> declaringOwners = WAITING_OWNERS_BY_SIGNATURE.get(signature);
        if (declaringOwners == null) {
            return false;
        }
        for (String declaring : declaringOwners) {
            if (relatedByHierarchy(declaring, owner, typePool, related)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether either type is assignable to the other}
     *
     * <p>Cached per woven class, like the substitution table's own assignability answers: a call
     * site's owner repeats heavily inside one class and the pool lookup is the only non-trivial
     * cost here. A type that will not resolve answers no, because a weaver that throws is worse
     * than one that marks nothing.
     *
     * @param declaring the internal name of the class declaring the waiting method
     * @param owner     the internal name written at the call site
     * @param typePool  the pool the weaving pass resolves types through
     * @param related   the per-class cache of assignability answers
     */
    private static boolean relatedByHierarchy(String declaring, String owner,
                                              TypePool typePool,
                                              Map<String, Boolean> related) {
        String key = declaring + "<>" + owner;
        Boolean cached = related.get(key);
        if (cached != null) {
            return cached;
        }
        boolean answer = false;
        try {
            TypePool.Resolution declared = typePool.describe(declaring.replace('/', '.'));
            TypePool.Resolution called = typePool.describe(owner.replace('/', '.'));
            if (declared.isResolved() && called.isResolved()) {
                answer = declared.resolve().isAssignableTo(called.resolve())
                        || called.resolve().isAssignableTo(declared.resolve());
            }
        } catch (RuntimeException resolutionFailed) {
            answer = false;
        }
        related.put(key, answer);
        return answer;
    }

    /**
     * {@return whether a call to this owner could still turn out to wait once its class is woven}
     *
     * <p>Excludes the caller's own class, which the buffering pass resolves exactly whichever
     * order the methods are declared in, and the platform, which is never woven and whose one
     * waiting method is already in the table by name. What is left is user and library code, the
     * only code whose weaving can add an entry later (#715).
     *
     * @param owner the invocation's owner, in internal form
     * @param callerInternalName the class being woven
     */
    private static boolean couldBeWovenLater(String owner, String callerInternalName) {
        if (owner.isEmpty() || owner.charAt(0) == '[' || owner.equals(callerInternalName)) {
            return false;
        }
        return !owner.startsWith("java/") && !owner.startsWith("javax/")
                && !owner.startsWith("jdk/") && !owner.startsWith("sun/")
                && !owner.startsWith("com/sun/") && !owner.startsWith(LIBRARY_ROOT_INTERNAL);
    }

    /** Buffers annotation visitor actions so they can be replayed to another visitor. */
    static final class BufferedAnnotationVisitor extends AnnotationVisitor {
        private final List<Consumer<AnnotationVisitor>> actions = new ArrayList<>();

        BufferedAnnotationVisitor() {
            super(Opcodes.ASM9);
        }

        void replay(AnnotationVisitor target) {
            if (target != null) {
                for (Consumer<AnnotationVisitor> action : actions) {
                    action.accept(target);
                }
            }
        }

        @Override
        public void visit(String name, Object value) {
            actions.add(av -> av.visit(name, value));
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            actions.add(av -> av.visitEnum(name, descriptor, value));
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            BufferedAnnotationVisitor nested = new BufferedAnnotationVisitor();
            actions.add(av -> nested.replay(av.visitAnnotation(name, descriptor)));
            return nested;
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            BufferedAnnotationVisitor nested = new BufferedAnnotationVisitor();
            actions.add(av -> nested.replay(av.visitArray(name)));
            return nested;
        }

        @Override
        public void visitEnd() {
            actions.add(AnnotationVisitor::visitEnd);
        }
    }

    /** Buffers method visitor actions and records calls to wait and local methods. */
    private static final class BufferedMethod extends MethodVisitor {
        private final int access;
        private final String name;
        private final String descriptor;
        private final @org.jspecify.annotations.Nullable String signature;
        private final String @org.jspecify.annotations.Nullable [] exceptions;
        private final String ownerInternalName;
        private final TypePool typePool;
        private final Map<String, Boolean> related;

        private boolean directlyWaits;
        /** The name of every method called, whatever its owner (#1732). */
        private final Set<String> calledNames = new HashSet<>();
        private final Set<String> calledLocalMethods = new HashSet<>();
        private final List<Consumer<MethodVisitor>> actions = new ArrayList<>();

        BufferedMethod(int access, String name, String descriptor,
                       @org.jspecify.annotations.Nullable String signature,
                       String @org.jspecify.annotations.Nullable [] exceptions,
                       String ownerInternalName,
                       TypePool typePool,
                       Map<String, Boolean> related) {
            super(Opcodes.ASM9);
            this.access = access;
            this.name = name;
            this.descriptor = descriptor;
            this.signature = signature;
            this.exceptions = exceptions == null ? null : exceptions.clone();
            this.ownerInternalName = ownerInternalName;
            this.typePool = typePool;
            this.related = related;
        }

        boolean directlyWaits() {
            return directlyWaits;
        }

        /** {@return whether this method may call one of {@code names}, going by the name alone} */
        boolean callsAnyOf(Set<String> names) {
            return !Collections.disjoint(calledNames, names);
        }

        Set<String> calledLocalMethods() {
            return calledLocalMethods;
        }

        String methodKey() {
            return name + descriptor;
        }

        int access() {
            return access;
        }

        String name() {
            return name;
        }

        String descriptor() {
            return descriptor;
        }

        @org.jspecify.annotations.Nullable String signature() {
            return signature;
        }

        String @org.jspecify.annotations.Nullable [] exceptions() {
            return exceptions == null ? null : exceptions.clone(); // NOPMD - null is ASM's "no throws clause"
        }

        void replay(MethodVisitor target) {
            for (Consumer<MethodVisitor> action : actions) {
                action.accept(target);
            }
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            calledNames.add(name);
            if ("java/lang/Object".equals(owner) && "wait".equals(name)) {
                directlyWaits = true;
            } else if (owner.equals(ownerInternalName)) {
                calledLocalMethods.add(name + descriptor);
            } else if (reachesWaitingMethod(owner, name + descriptor, typePool, related)) {
                directlyWaits = true;
            }
            actions.add(mv -> mv.visitMethodInsn(opcode, owner, name, descriptor, isInterface));
        }

        @Override
        public void visitInsn(int opcode) {
            actions.add(mv -> mv.visitInsn(opcode));
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            actions.add(mv -> mv.visitIntInsn(opcode, operand));
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            actions.add(mv -> mv.visitVarInsn(opcode, varIndex));
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            actions.add(mv -> mv.visitTypeInsn(opcode, type));
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            actions.add(mv -> mv.visitFieldInsn(opcode, owner, name, descriptor));
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor,
                                           Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            Object[] clonedArguments = bootstrapMethodArguments == null
                    ? null : bootstrapMethodArguments.clone();
            actions.add(mv -> mv.visitInvokeDynamicInsn(name, descriptor,
                    bootstrapMethodHandle, clonedArguments));
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            actions.add(mv -> mv.visitJumpInsn(opcode, label));
        }

        @Override
        public void visitLabel(Label label) {
            actions.add(mv -> mv.visitLabel(label));
        }

        @Override
        public void visitLdcInsn(Object value) {
            actions.add(mv -> mv.visitLdcInsn(value));
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            actions.add(mv -> mv.visitIincInsn(varIndex, increment));
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            Label[] clonedLabels = labels == null ? null : labels.clone();
            actions.add(mv -> mv.visitTableSwitchInsn(min, max, dflt, clonedLabels));
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            int[] clonedKeys = keys == null ? null : keys.clone();
            Label[] clonedLabels = labels == null ? null : labels.clone();
            actions.add(mv -> mv.visitLookupSwitchInsn(dflt, clonedKeys, clonedLabels));
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            actions.add(mv -> mv.visitMultiANewArrayInsn(descriptor, numDimensions));
        }

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            actions.add(mv -> mv.visitTryCatchBlock(start, end, handler, type));
        }

        @Override
        public void visitLocalVariable(String name, String descriptor, String signature,
                                       Label start, Label end, int index) {
            actions.add(mv -> mv.visitLocalVariable(name, descriptor, signature, start, end, index));
        }

        @Override
        public void visitLineNumber(int line, Label start) {
            actions.add(mv -> mv.visitLineNumber(line, start));
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            actions.add(mv -> mv.visitMaxs(maxStack, maxLocals));
        }

        @Override
        public void visitEnd() {
            actions.add(MethodVisitor::visitEnd);
        }

        @Override
        public void visitParameter(String name, int access) {
            actions.add(mv -> mv.visitParameter(name, access));
        }

        @Override
        public void visitAnnotableParameterCount(int parameterCount, boolean visible) {
            actions.add(mv -> mv.visitAnnotableParameterCount(parameterCount, visible));
        }

        @Override
        public void visitAttribute(Attribute attribute) {
            actions.add(mv -> mv.visitAttribute(attribute));
        }

        @Override
        public void visitCode() {
            actions.add(MethodVisitor::visitCode);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            Object[] clonedLocal = local == null ? null : local.clone();
            Object[] clonedStack = stack == null ? null : stack.clone();
            actions.add(mv -> mv.visitFrame(type, numLocal, clonedLocal, numStack, clonedStack));
        }

        @Override
        public AnnotationVisitor visitAnnotationDefault() {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            actions.add(mv -> av.replay(mv.visitAnnotationDefault()));
            return av;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            actions.add(mv -> av.replay(mv.visitAnnotation(descriptor, visible)));
            return av;
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath,
                                                     String descriptor, boolean visible) {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            actions.add(mv -> av.replay(mv.visitTypeAnnotation(typeRef, typePath, descriptor, visible)));
            return av;
        }

        @Override
        public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor,
                                                          boolean visible) {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            actions.add(mv -> av.replay(mv.visitParameterAnnotation(parameter, descriptor, visible)));
            return av;
        }

        @Override
        public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath,
                                                     String descriptor, boolean visible) {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            actions.add(mv -> av.replay(mv.visitInsnAnnotation(typeRef, typePath, descriptor, visible)));
            return av;
        }

        @Override
        public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath,
                                                         String descriptor, boolean visible) {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            actions.add(mv -> av.replay(mv.visitTryCatchAnnotation(typeRef, typePath, descriptor, visible)));
            return av;
        }

        @Override
        public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath,
                                                              Label[] start, Label[] end,
                                                              int[] index, String descriptor,
                                                              boolean visible) {
            BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
            Label[] clonedStart = start == null ? null : start.clone();
            Label[] clonedEnd = end == null ? null : end.clone();
            int[] clonedIndex = index == null ? null : index.clone();
            actions.add(mv -> av.replay(mv.visitLocalVariableAnnotation(typeRef, typePath,
                    clonedStart, clonedEnd, clonedIndex, descriptor, visible)));
            return av;
        }
    }

    /**
     * {@return {@code wrapper}, able to read the supertypes of the class it weaves through
     * {@code loader}} Only the monitor table, the one carrying the loop back-edge hook, uses it:
     * a helper a subclass inherits is declared on a superclass the JVM loads, and weaves, only
     * after the subclass, and under -javaagent nothing weaves the subclass again (#1607). Any
     * other wrapper comes back as it is.
     *
     * @param wrapper a wrapper {@link #monitorSubstitutions} or another table returned
     * @param loader  the loader defining the class about to be woven, {@code null} for the bootstrap
     */
    static AsmVisitorWrapper forLoader(AsmVisitorWrapper wrapper,
                                       @org.jspecify.annotations.Nullable ClassLoader loader) {
        if (wrapper instanceof SubstitutionWrapper table && table.carriesTheLoopHook()) {
            return new SubstitutionWrapper(table.targets(), table.sparesTypeInitializer(),
                    ClassFileLocator.ForClassLoader.of(loader));
        }
        return wrapper;
    }

    /** Supertypes already read for their waiting methods, so each is read at most once per JVM (#1607). */
    private static final Set<String> READ_SUPERTYPES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Reads the waiting methods of the supertype of {@code type} that declares {@code signature},
     * when no woven class has registered them yet (#1607).
     *
     * <p>Under -javaagent a class is woven as it loads, and the JVM loads a superclass while it
     * defines the subclass, after the subclass's bytes went through the transformer; a transformer
     * installed without retransformation never sees the subclass again. So a loop around a helper
     * the subclass inherits went unmarked for good, which is commons-pool2's
     * {@code GenericObjectPool.create} around {@code BaseGenericObjectPool.wait(Object, Duration)}.
     * The superclass's bytes are already on the loader's class path: they are read here, the same
     * way Byte Buddy's type pool reads them inside a transform, and its waiting methods are
     * registered exactly as weaving it will register them, so its own weave finds nothing new.
     * Only the class's own waits and its local calls to them count. Platform and library types
     * are never woven and are not read, and a type that will not resolve or read costs its mark
     * and nothing else.
     *
     * @param type      the class being woven
     * @param signature the inherited method's name and descriptor
     * @param locator   where the woven class's loader finds class files
     */
    private static void learnWaitsOfDeclaringSupertype(TypeDescription type, String signature,
                                                       ClassFileLocator locator) {
        try {
            TypeDescription.Generic superClass = type.getSuperClass();
            for (int depth = 0; superClass != null && depth < 32; depth++) {
                TypeDescription declaring = superClass.asErasure();
                String internalName = declaring.getInternalName();
                if (!couldBeWovenLater(internalName, "")) {
                    return;
                }
                if (declaresMethod(declaring, signature)) {
                    if (READ_SUPERTYPES.add(internalName)) {
                        // Through the same repair the agent's readers apply: an on-disk class JaCoCo
                        // rewrote offline fails ASM's reader otherwise (#2120 review).
                        registerWaitingMethods(internalName,
                                StrayCodeLabels.withoutStrayRanges(locator.locate(declaring.getName()).resolve()));
                    }
                    return;
                }
                superClass = declaring.getSuperClass();
            }
        } catch (java.io.IOException | RuntimeException unreadable) { // NOPMD - a weaver that throws is worse than a missing mark
            // Left unmarked, as before #1607.
        }
    }

    /** {@return whether {@code type} itself declares a method with this name and descriptor} */
    private static boolean declaresMethod(TypeDescription type, String signature) {
        for (MethodDescription.InDefinedShape method : type.getDeclaredMethods()) {
            if (signature.equals(method.getInternalName() + method.getDescriptor())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Registers the methods of one class file that call {@code Object.wait}, directly or through a
     * method of the same class, as weaving the class registers them.
     */
    private static void registerWaitingMethods(String internalName, byte[] classFile) {
        Set<String> waiting = new HashSet<>();
        Map<String, Set<String>> localCalls = new HashMap<>();
        new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                String key = name + descriptor;
                Set<String> calls = localCalls.computeIfAbsent(key, ignored -> new HashSet<>());
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        if ("java/lang/Object".equals(owner) && "wait".equals(method)) {
                            waiting.add(key);
                        } else if (owner.equals(internalName)) {
                            calls.add(method + desc);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> method : localCalls.entrySet()) {
                if (!waiting.contains(method.getKey()) && !Collections.disjoint(method.getValue(), waiting)) {
                    waiting.add(method.getKey());
                    changed = true;
                }
            }
        }
        for (String method : waiting) {
            KNOWN_WAITING_METHODS.add(internalName + "." + method);
            if (WAITING_OWNERS_BY_SIGNATURE
                    .computeIfAbsent(method, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                    .add(internalName)) {
                StaleCallerRetransformer.signatureBecameWaiting(method, internalName);
            }
        }
    }

    /** A static initializer as a caller key: its name plus its descriptor. */
    private static final String TYPE_INITIALIZER = "<clinit>()V";

    /**
     * {@return the private methods, as name plus descriptor, that only the class's static
     * initializer reaches, directly or through other such methods} (#1616)
     *
     * <p>They run inside the initializer, under the class's initialization lock, before another
     * thread can see what they built, as the initializer's own code does. A method is left out
     * when anything else in the class calls it, when the class hands it out as a method handle
     * (a method reference, for one), or when the class is in a nest: since Java 11 a nested class
     * calls its host's private methods directly, from code this analysis never reads. Leaving one
     * out weaves it as before, so the answer errs toward recording.
     *
     * @param bytes the class file
     */
    static Set<String> initializerOnlyHelpers(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        String self = reader.getClassName();
        Set<String> privateMethods = new HashSet<>();
        Map<String, Set<String>> callers = new HashMap<>();
        Set<String> handedOut = new HashSet<>();
        boolean[] inANest = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitNestHost(String nestHost) {
                inANest[0] = true;
            }

            @Override
            public void visitNestMember(String nestMember) {
                inANest[0] = true;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                String caller = name + descriptor;
                if ((access & Opcodes.ACC_PRIVATE) != 0) {
                    privateMethods.add(caller);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String callee,
                                                String calleeDescriptor, boolean isInterface) {
                        if (self.equals(owner)) {
                            callers.computeIfAbsent(callee + calleeDescriptor, k -> new HashSet<>())
                                    .add(caller);
                        }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String dynamicName, String dynamicDescriptor,
                                                       Handle bootstrap, Object... arguments) {
                        handOut(bootstrap);
                        for (Object argument : arguments) {
                            handOut(argument);
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        handOut(value);
                    }
                };
            }

            /* Marks a method of this class that a handle names, and anything a dynamic constant names. */
            private void handOut(Object constant) {
                if (constant instanceof Handle handle) {
                    if (self.equals(handle.getOwner())) {
                        handedOut.add(handle.getName() + handle.getDesc());
                    }
                } else if (constant instanceof ConstantDynamic dynamic) {
                    handOut(dynamic.getBootstrapMethod());
                    for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                        handOut(dynamic.getBootstrapMethodArgument(i));
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (inANest[0]) {
            return Set.of();
        }
        // The largest set whose every caller is the initializer or a member: a method that calls
        // itself, or two that call each other, stay in, which removing one at a time would lose.
        Set<String> spared = new HashSet<>();
        for (String method : privateMethods) {
            if (!TYPE_INITIALIZER.equals(method) && !handedOut.contains(method)
                    && callers.containsKey(method)) {
                spared.add(method);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = spared.removeIf(method -> {
                for (String caller : callers.getOrDefault(method, Set.of())) {
                    if (!TYPE_INITIALIZER.equals(caller) && !spared.contains(caller)) {
                        return true;
                    }
                }
                return false;
            });
        }
        // Of those, only what the initializer actually reaches: two private methods calling only
        // each other are dead code, not initializer code.
        Set<String> reached = new HashSet<>();
        Deque<String> work = new ArrayDeque<>();
        work.push(TYPE_INITIALIZER);
        while (!work.isEmpty()) {
            String caller = work.pop();
            for (String method : spared) {
                if (!reached.contains(method)
                        && callers.getOrDefault(method, Set.of()).contains(caller)) {
                    reached.add(method);
                    work.push(method);
                }
            }
        }
        return Set.copyOf(reached);
    }

    /** Applies one table of {@link Target}s to every method of a woven class. */
    private record SubstitutionWrapper(List<Target> targets, boolean sparesTypeInitializer,
                                       @org.jspecify.annotations.Nullable ClassFileLocator supertypes)
            implements AsmVisitorWrapper {

        SubstitutionWrapper(List<Target> targets) {
            this(targets, false);
        }

        SubstitutionWrapper(List<Target> targets, boolean sparesTypeInitializer) {
            this(targets, sparesTypeInitializer, null);
        }

        /** {@return whether this table substitutes a no-argument {@code poll()}, whose call sites get verdicts (#1278)} */
        boolean judgesPolls() {
            for (Target target : targets) {
                if (!target.isStatic() && "poll".equals(target.methodName())
                        && "()Ljava/lang/Object;".equals(target.callSiteDescriptor())) {
                    return true;
                }
            }
            return false;
        }

        /** {@return whether the class declares a private method, the only kind {@link #initializerOnlyHelpers} can spare} */
        private static boolean declaresAPrivateMethod(MethodList<?> methods) {
            for (MethodDescription method : methods) {
                if (method.isPrivate()) {
                    return true;
                }
            }
            return false;
        }

        /** {@return the helpers {@link #initializerOnlyHelpers} spares, or none when the analysis fails, which weaves them all} */
        private static Set<String> sparedHelpers(byte[] bytes) {
            try {
                return initializerOnlyHelpers(bytes);
            } catch (RuntimeException | LinkageError e) {
                return Set.of();
            }
        }

        /** {@return the poll verdicts of {@link QueuePollAnalysis}, or none when the analysis fails, which weaves every poll as checked} */
        private static Map<String, List<Boolean>> uncheckedPolls(byte[] bytes) {
            try {
                return QueuePollAnalysis.uncheckedByMethod(bytes);
            } catch (RuntimeException | LinkageError e) {
                return Map.of();
            }
        }

        /** {@return a visitor substituting each method of the class as it arrives} */
        private ClassVisitor streaming(TypeDescription instrumentedType, ClassVisitor classVisitor,
                                       TypePool typePool, Map<String, Boolean> assignable,
                                       Map<String, List<Boolean>> pollVerdicts,
                                       Set<String> initializerHelpers) {
            return new ClassVisitor(Opcodes.ASM9, classVisitor) {
                private @org.jspecify.annotations.Nullable String sourceFile;

                @Override
                public void visitSource(String source, String debug) {
                    sourceFile = source;
                    super.visitSource(source, debug);
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor delegate =
                            super.visitMethod(access, name, descriptor, signature, exceptions);
                    // The collection table leaves a type initializer alone, as
                    // FieldAccessWeaver does: it runs once, under the class's initialization
                    // lock, before another thread can read what it built, so a table it
                    // fills cannot race with the reads that follow. A private method only the
                    // initializer reaches runs inside it the same way, so it is spared too
                    // (FreeMarker's putBI, #1616); any other method it calls is substituted.
                    if (delegate == null
                            || (sparesTypeInitializer && ("<clinit>".equals(name)
                                    || initializerHelpers.contains(name + descriptor)))) {
                        return delegate;
                    }
                    // A bridge calls the method that overrides the wider one with narrower types.
                    // That call names a row's own type too, and its hook would call the wider one,
                    // which is the bridge again, until the stack ran out.
                    if ((access & Opcodes.ACC_BRIDGE) != 0) {
                        return delegate;
                    }
                    return new SubstitutingMethodVisitor(delegate, targets, typePool, assignable,
                            access, name, descriptor, instrumentedType.getInternalName(),
                            Collections.emptySet(), null)
                            .withUncheckedPolls(pollVerdicts.getOrDefault(name + descriptor, List.of()))
                            .from(sourceFile);
                }
            };
        }

        /** {@return whether this is the monitor table, the one that marks loops around waits} */
        boolean carriesTheLoopHook() {
            for (Target target : targets) {
                if (target.hasLoopBackEdgeHook()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Asks for {@code COMPUTE_MAXS}, never {@code COMPUTE_FRAMES}: a synchronized-method
         * variant loads the monitor on top of the call's own arguments, one value deeper than the
         * method was compiled for. The agent always weaves monitors next to these tables, and that
         * visitor asks too, but a table applied on its own must not depend on it (#796).
         */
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
            // Never substitute inside the library itself. AgentCollectionHooks.mapPut ends by
            // calling Map.put, so weaving it would replace that call with a call to itself. The
            // agent's global ignore already excludes the root; this guard keeps the property
            // local to the class that depends on it.
            if (instrumentedType.getName().startsWith(LIBRARY_ROOT)) {
                return classVisitor;
            }
            // Owner-to-entry assignability answers, per woven class: owners repeat heavily
            // inside one class, and the pool lookup is the only non-trivial cost here.
            Map<String, Boolean> assignable = new HashMap<>();
            // Only the monitor table carries a back-edge hook, and only it pays for buffering.
            // Every other table emits each method as it arrives.
            Target loopHook = null;
            for (Target target : targets) {
                if (target.hasLoopBackEdgeHook()) {
                    loopHook = target;
                    break;
                }
            }
            if (loopHook == null) {
                boolean judgesPolls = judgesPolls();
                boolean sparesHelpers = sparesTypeInitializer && declaresAPrivateMethod(methods);
                if (!judgesPolls && !sparesHelpers) {
                    return streaming(instrumentedType, classVisitor, typePool, assignable, Map.of(),
                            Set.of());
                }
                // A poll's verdict needs the whole method, so the class is buffered as handed to
                // this wrapper, analysed, then replayed through the substitution (#1278), as
                // FieldAccessWeaver does for its store verdicts (#1191). A method grown past 32 KB is
                // rewritten with the raised frame limits (#1992).
                ClassWriter buffer = FrameComputeLimits.raised(new ClassWriter(0));
                return new ClassVisitor(Opcodes.ASM9, buffer) {
                    @Override
                    public void visitEnd() {
                        super.visitEnd();
                        byte[] bytes = buffer.toByteArray();
                        new ClassReader(bytes).accept(streaming(instrumentedType, classVisitor, typePool,
                                assignable, judgesPolls ? uncheckedPolls(bytes) : Map.of(),
                                sparesHelpers ? sparedHelpers(bytes) : Set.of()), readerFlags);
                    }
                };
            }
            // Past here the whole class is buffered and replayed at visitEnd, because a loop
            // around a wait can be in a method declared before the one that waits (#707) and a
            // MethodVisitor learns of the callee only as it passes. The cheaper shapes are both
            // unavailable: an AsmVisitorWrapper is handed a ClassVisitor and never the class
            // bytes, so there is nothing to run a second ClassReader over, and Byte Buddy's
            // shaded ASM ships no tree API to hold a method in. Buffering is bounded by one
            // class, which the format already bounds; what it costs is paid once per woven class.
            Target finalLoopHook = loopHook;
            Set<String> trackedNames = new HashSet<>();
            for (Target target : targets) {
                if (target.hasLoopBackEdgeHook()) {
                    trackedNames.add(target.methodName());
                }
            }
            List<BufferedMethod> bufferedMethods = new ArrayList<>();
            return new ClassVisitor(Opcodes.ASM9, classVisitor) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    BufferedMethod bm = new BufferedMethod(access, name, descriptor, signature,
                            exceptions, instrumentedType.getInternalName(), typePool, assignable);
                    bufferedMethods.add(bm);
                    return bm;
                }

                @Override
                public void visitEnd() {
                    Set<String> declaredMethods = new HashSet<>();
                    for (BufferedMethod bm : bufferedMethods) {
                        declaredMethods.add(bm.methodKey());
                    }
                    Set<String> waitingMethods = new HashSet<>();
                    for (BufferedMethod bm : bufferedMethods) {
                        if (bm.directlyWaits() || callsAnInheritedWaitingMethod(bm, declaredMethods)) {
                            waitingMethods.add(bm.methodKey());
                        }
                    }
                    boolean changed = true;
                    while (changed) {
                        changed = false;
                        for (BufferedMethod bm : bufferedMethods) {
                            String key = bm.methodKey();
                            if (!waitingMethods.contains(key)) {
                                for (String callee : bm.calledLocalMethods()) {
                                    if (waitingMethods.contains(callee)) {
                                        waitingMethods.add(key);
                                        changed = true;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    String ownerPrefix = instrumentedType.getInternalName() + ".";
                    for (String m : waitingMethods) {
                        KNOWN_WAITING_METHODS.add(ownerPrefix + m);
                        boolean newToTheIndex = WAITING_OWNERS_BY_SIGNATURE
                                .computeIfAbsent(m, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                                .add(instrumentedType.getInternalName());
                        if (newToTheIndex) {
                            // Callers woven before this class could not resolve the signature and
                            // carry no mark. Hand them over to be woven again (#715).
                            StaleCallerRetransformer.signatureBecameWaiting(
                                    m, instrumentedType.getInternalName());
                        }
                    }
                    for (BufferedMethod bm : bufferedMethods) {
                        // A method that waits, here or through a helper of this class, is first
                        // replayed into nothing to learn which of its waits a marked loop
                        // encloses (#1555); the emitting replay confirms each as it returns. So is
                        // one that awaits a Condition, which is no waiting helper to its callers
                        // (#1732). Going by the name only costs a replay that finds nothing.
                        Set<Integer> enclosed = new HashSet<>();
                        Map<Label, Boolean> decided = Collections.emptyMap();
                        if ((waitingMethods.contains(bm.methodKey()) || bm.callsAnyOf(trackedNames))
                                && finalLoopHook.waitReturnedHookName() != null) {
                            SubstitutingMethodVisitor dry = new SubstitutingMethodVisitor(
                                    new MethodVisitor(Opcodes.ASM9) { },
                                    targets, typePool, assignable, bm.access(), bm.name(), bm.descriptor(),
                                    instrumentedType.getInternalName(), waitingMethods, finalLoopHook)
                                    .collectingEnclosedCalls(enclosed);
                            bm.replay(dry);
                            decided = dry.loopDecisions();
                        }
                        MethodVisitor downstream = super.visitMethod(bm.access(), bm.name(),
                                bm.descriptor(), bm.signature(), bm.exceptions());
                        SubstitutingMethodVisitor smv = new SubstitutingMethodVisitor(
                                downstream, targets, typePool, assignable, bm.access(), bm.name(),
                                bm.descriptor(), instrumentedType.getInternalName(), waitingMethods,
                                finalLoopHook)
                                .withEnclosedCalls(enclosed)
                                .withLoopDecisions(decided)
                                .withDeclaredMethods(declaredMethods);
                        bm.replay(smv);
                    }
                    super.visitEnd();
                }

                /*
                 * {@return whether {@code bm} calls, under this class's own name, a method this
                 * class does not declare and a woven supertype does that waits} The call compiles
                 * to the subclass's name, as commons-pool2's {@code GenericObjectPool.create} calls
                 * {@code BaseGenericObjectPool.wait(Object, Duration)} (#1607), so it reads as a
                 * local call, and a local method nobody here declares can never be in the local
                 * waiting set.
                 */
                private boolean callsAnInheritedWaitingMethod(BufferedMethod bm, Set<String> declaredMethods) {
                    for (String callee : bm.calledLocalMethods()) {
                        if (declaredMethods.contains(callee)) {
                            continue;
                        }
                        String self = instrumentedType.getInternalName();
                        if (reachesWaitingMethod(self, callee, typePool, assignable)) {
                            return true;
                        }
                        if (supertypes != null) {
                            learnWaitsOfDeclaringSupertype(instrumentedType, callee, supertypes);
                            if (reachesWaitingMethod(self, callee, typePool, assignable)) {
                                return true;
                            }
                        }
                    }
                    return false;
                }
            };
        }
    }

    /** The bootstrap owner whose implementation handles a method reference can name (#550). */
    private static final String LAMBDA_METAFACTORY = "java/lang/invoke/LambdaMetafactory";

    /** {@code LambdaMetafactory.FLAG_SERIALIZABLE}, which marks a lambda that must be left alone. */
    private static final int FLAG_SERIALIZABLE = 1;

    /**
     * {@return the implementation of a lambda or method reference that a weaver may point at a hook, or {@code null}}
     *
     * <p>Deliberately narrow, because this is the one kind of {@code invokedynamic} the weavers change. Only
     * {@code LambdaMetafactory} bootstraps are read, and only through ASM's {@link Handle}, never a constant parser:
     * parsing every bootstrap's constants is what made every Java record fail to instrument under
     * {@code MemberSubstitution}, and {@code ObjectMethods}, {@code StringConcatFactory} and everything else pass
     * through as the same array. A serializable lambda is left alone too: its generated
     * {@code $deserializeLambda$} compares the implementation method with the one it was compiled against, so a
     * rewritten handle would make it fail to deserialize.
     *
     * @param bootstrap the bootstrap method handle
     * @param arguments the bootstrap arguments as ASM decoded them
     */
    static @org.jspecify.annotations.Nullable Handle replaceableImplementation(Handle bootstrap,
                                                                               Object[] arguments) {
        if (!LAMBDA_METAFACTORY.equals(bootstrap.getOwner())
                || arguments.length < 3
                || !(arguments[1] instanceof Handle implementation)) {
            return null;
        }
        boolean alternate = "altMetafactory".equals(bootstrap.getName());
        if (!alternate && !"metafactory".equals(bootstrap.getName())) {
            return null;
        }
        if (alternate && arguments.length > 3 && arguments[3] instanceof Integer flags
                && (flags & FLAG_SERIALIZABLE) != 0) {
            return null;
        }
        return implementation;
    }

    /**
     * {@return the {@code invokedynamic} descriptor, with a captured receiver typed as the hook takes it}
     *
     * <p>{@code LambdaMetafactory} requires each captured argument's type to equal the implementation's parameter
     * type exactly, not merely be assignable to it. A bound {@code lock::lock} captures a {@code ReentrantLock} and
     * the hook takes a {@code Lock}, so the factory refused the rewritten handle with "Type mismatch in captured
     * lambda parameter 0" until the captured receiver was declared as the hook's type. The value on the stack is
     * unchanged and is a subtype of that type, which the verifier accepts. An unbound reference captures nothing,
     * and the factory adapts a non-captured argument leniently, so its descriptor is returned as it was.
     *
     * @param descriptor the call site's {@code invokedynamic} descriptor
     * @param receiver   the internal name of the type the hook takes the receiver as
     */
    static String capturingReceiverAs(String descriptor, String receiver) {
        Type[] captured = Type.getArgumentTypes(descriptor);
        if (captured.length == 0 || captured[0].getSort() != Type.OBJECT
                || receiver.equals(captured[0].getInternalName())) {
            return descriptor;
        }
        captured[0] = Type.getObjectType(receiver);
        return Type.getMethodDescriptor(Type.getReturnType(descriptor), captured);
    }

    /** Rewrites matching virtual and interface invocations; passes every other instruction through. */
    private static final class SubstitutingMethodVisitor extends MethodVisitor {

        private final List<Target> targets;
        private final TypePool typePool;
        private final Map<String, Boolean> assignable;

        /** Whether the method being visited takes a monitor from its {@code ACC_SYNCHRONIZED} flag. */
        private final boolean enclosingIsSynchronized;

        /** Whether that monitor is the class rather than {@code this}. */
        private final boolean enclosingIsStatic;

        /**
         * Whether {@code this} may be loaded from local 0 here: an instance method other than a
         * constructor, where it may still be uninitialised, until the first store to local 0, after
         * which the slot may hold something else (#751).
         */
        private boolean thisIsLoadable;

        /**
         * Whether the stack map frame in force still has {@code this} in local 0. javac keeps it in
         * every frame of an instance method, but a shrinker may drop it where it is dead (Armeria's
         * shaded Guava, Splitter.splitToList, has a loop frame of locals=[TOP, TOP, ...]), and an
         * ALOAD 0 there fails verification (#1984 for constructors). Assumed true until a frame says
         * otherwise (#2055).
         */
        private boolean thisInFrame = true;

        /** How many verification-type entries the frame in force holds, to follow a chop frame. */
        private int frameLocals;

        /** The class being woven, for loading its {@code Class} as a static method's monitor. */
        private final String owningClassInternalName;

        /** Set of method keys (name + descriptor) in this class known to invoke Object.wait. */
        private final Set<String> waitingMethods;

        /** Target supplying the loop back-edge hook when a waiting method is called. */
        private final @org.jspecify.annotations.Nullable Target loopHookTarget;

        /**
         * Signatures this method called that could not be resolved to a waiting method, kept
         * until the method ends (#715). Under load-time weaving an unresolved call usually means
         * the callee's class has not been loaded yet, not that it never waits.
         */
        private final List<String> unresolvedCalls = new ArrayList<>();

        /**
         * Whether any jump in this method went backwards, which is the only thing that can turn
         * an unresolved call into a missing mark. A method without one is not worth remembering.
         */
        private boolean sawBackwardJump;

        /** Positions where conditional jump instructions were visited. */
        private final List<Integer> conditionalJumpsAt = new ArrayList<>();

        /** The target label of each conditional jump, keyed by its position (#1551). */
        private final Map<Integer, Label> conditionalJumpTargets = new HashMap<>();

        /** The opcode of each conditional jump, keyed by its position (#1605). */
        private final Map<Integer, Integer> conditionalJumpOpcodes = new HashMap<>();

        /** A jump: the position it was visited at and one label it may go to (#1725). */
        private record Edge(int from, Label to) { }

        /** Every jump so far, a switch once per label (#1725). */
        private final List<Edge> edges = new ArrayList<>();

        /** The labels exception handlers start at (#1725). */
        private final Set<Label> handlers = new HashSet<>();

        /** {@link #position} at each {@code MONITORENTER}, and each call that by its name takes a lock (#1725). */
        private final List<Integer> monitorEntersAt = new ArrayList<>();

        /** The positions of labels that only a jump reaches: the code in front of them leaves (#1725). */
        private final Set<Integer> labelsAfterALeave = new HashSet<>();

        /** Whether the latest instruction was a return, a throw or a {@code goto}. */
        private boolean justLeft;

        /**
         * What the latest instructions left on the stack, when that is a field or the result of a
         * call without arguments, spelled so that two reads of the same thing are equal; {@code null}
         * after anything else. Only kept where loops are judged (#1725).
         */
        private @org.jspecify.annotations.Nullable String justRead;

        /** What each conditional jump tested, keyed by its position, where {@link #justRead} knew. */
        private final Map<Integer, String> conditionalJumpReads = new HashMap<>();

        /** How often each local was stored to, so a read through a changed local is another read. */
        private final Map<Integer, Integer> storesByLocal = new HashMap<>();

        /** The positions labels were visited at (#1605). */
        private final Set<Integer> labelPositions = new HashSet<>();

        /**
         * The positions a return or a throw was visited at: the value {@link #position} had, so an
         * exit right after a jump and before the next label shares that label's position (#1605).
         */
        private final Set<Integer> exitsAt = new HashSet<>();

        /**
         * The target label of each unconditional {@code goto}, keyed by the position it was
         * visited at, so the instruction in front of a label can be asked whether it was one
         * (#710). Only a loop-rotating compiler emits the shape it answers
         * for, so under javac the lookup runs and never leads to a mark.
         */
        private final Map<Integer, Label> unconditionalJumpsAt = new HashMap<>();

        /**
         * The target whose substituted call was the instruction just emitted, when that target
         * has a discarded-result hook; {@code null} after anything else.
         *
         * <p>A one-instruction lookahead written as a one-instruction memory. Its only consumer
         * is {@link #visitInsn}: a {@code POP} arriving while it is set is the caller discarding
         * the result, and is replaced by the hook. Every other visit method clears it, including
         * the ones that emit no instruction, because a label or a frame between the call and a
         * {@code POP} means the {@code POP} is reachable another way and may not be consuming
         * this call's result at all. A stale value here would rewrite an unrelated {@code POP}
         * into a call whose parameter does not match what is on the stack, which is a
         * {@code VerifyError} in somebody else's class at load time - so the override list is
         * gated by {@code SubstitutingVisitorClearsLookaheadEverywhereTest}.
         */
        private @org.jspecify.annotations.Nullable Target justSubstituted;

        /**
         * The most recent substituted target that wants a loop back-edge hook; {@code null} until
         * there is one, which keeps a method without such a call free of the check in
         * {@link #visitJumpInsn}.
         */
        private @org.jspecify.annotations.Nullable Target loopTracked;

        /** A count of labels and tracked calls visited so far: the order, not an offset. */
        private int position;

        /** {@link #position} of the latest tracked call. */
        private int loopTrackedAt;

        /** Where each label was visited, so a jump to one already seen reads as backward. */
        private final Map<Label, Integer> labelsVisitedAt = new HashMap<>();

        /** {@link #position} of each tracked call, in the order they were visited (#1555). */
        private final List<Integer> trackedPositions = new ArrayList<>();

        /**
         * On a dry replay, where the ordinals of the tracked calls a marked back-edge encloses go;
         * {@code null} on the replay that emits (#1555).
         */
        private @org.jspecify.annotations.Nullable Set<Integer> enclosedOut;

        /**
         * The ordinals a dry replay of this method found enclosed by a marked loop. Each gets the
         * wait-returned call right after it, so a loop that leaves after waking by {@code return}
         * or {@code break}, past the {@code goto} that closes it, still confirms the wait (#1555).
         */
        private Set<Integer> enclosedIn = Collections.emptySet();

        /**
         * Makes this a dry replay that records into {@code out} which tracked calls a marked loop
         * encloses, and hands nothing over at its end. {@return this}
         */
        SubstitutingMethodVisitor collectingEnclosedCalls(Set<Integer> out) {
            this.enclosedOut = out;
            return this;
        }

        /**
         * Each loop head's mark decision as of its latest back-edge. On a dry replay this ends as
         * the decision at the loop's last back-edge, where every label inside the loop has been
         * visited; the emitting replay applies it to every back-edge of that head (#1733). Judged
         * at the first of two jumps back, a test after the wait that jumped forward to code still
         * inside the loop looked like one that leaves it.
         */
        private final Map<Label, Boolean> loopDecisions = new HashMap<>();

        /** On a dry replay, the tracked calls each head that marks encloses, as of its latest back-edge. */
        private final Map<Label, Set<Integer>> enclosedByHead = new HashMap<>();

        /** What a dry replay decided per loop head; empty when none ran. */
        private Map<Label, Boolean> settledDecisions = Collections.emptyMap();

        /** {@return the decision a dry replay reached at each loop head's last back-edge} */
        Map<Label, Boolean> loopDecisions() {
            return loopDecisions;
        }

        /** Hands this replay what a dry one decided per loop head. {@return this} */
        SubstitutingMethodVisitor withLoopDecisions(Map<Label, Boolean> decided) {
            this.settledDecisions = decided;
            return this;
        }

        /** Hands this replay what a dry one found. {@return this} */
        SubstitutingMethodVisitor withEnclosedCalls(Set<Integer> in) {
            this.enclosedIn = in;
            return this;
        }

        /** The {@code name + descriptor} of every method the woven class declares (#1607). */
        private Set<String> declaredMethods = Collections.emptySet();

        /** Hands this replay the methods its class declares. {@return this} */
        SubstitutingMethodVisitor withDeclaredMethods(Set<String> declared) {
            this.declaredMethods = declared;
            return this;
        }

        /**
         * {@return whether a call names this class but a method it does not declare} That method
         * is inherited, so whether it waits is up to a supertype that may be woven later: a
         * subclass loads, and is woven, before the JVM resolves its superclass (#1607). Only an
         * emitting replay with its class's methods handed over can answer yes.
         */
        private boolean inheritedUnderTheOwnName(String owner, String signature) {
            return !declaredMethods.isEmpty() && owner.equals(owningClassInternalName)
                    && !declaredMethods.contains(signature);
        }

        /** Records a tracked call at the current position. {@return whether a marked loop encloses it} */
        private boolean trackCall() {
            int ordinal = trackedPositions.size();
            trackedPositions.add(position);
            return enclosedIn.contains(ordinal);
        }

        /**
         * Emits the wait-returned call right after a tracked call a marked loop encloses (#1555):
         * a static {@code ()V} call, which takes and leaves nothing, so the stack after the call
         * is what the next instruction expects.
         */
        private void enclosedCallReturned(Target hook) {
            String returned = hook.waitReturnedHookName();
            if (returned != null) {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hook.hookOwnerInternalName(), returned, "()V", false);
            }
        }

        SubstitutingMethodVisitor(MethodVisitor delegate, List<Target> targets,
                                  TypePool typePool, Map<String, Boolean> assignable,
                                  int access, String methodName, String methodDescriptor,
                                  String owningClassInternalName,
                                  Set<String> waitingMethods,
                                  @org.jspecify.annotations.Nullable Target loopHookTarget) {
            super(Opcodes.ASM9, delegate);
            this.targets = targets;
            this.enclosingName = methodName;
            this.typePool = typePool;
            this.assignable = assignable;
            this.enclosingIsSynchronized = (access & Opcodes.ACC_SYNCHRONIZED) != 0;
            this.enclosingIsStatic = (access & Opcodes.ACC_STATIC) != 0;
            this.thisIsLoadable = !enclosingIsStatic && !"<init>".equals(methodName);
            this.frameLocals = (enclosingIsStatic ? 0 : 1) + Type.getArgumentTypes(methodDescriptor).length;
            this.owningClassInternalName = owningClassInternalName;
            this.waitingMethods = waitingMethods;
            this.loopHookTarget = loopHookTarget;
        }

        /** Per {@code poll()} call of this method, in order, whether its result goes unchecked (#1278). */
        private List<Boolean> uncheckedPolls = List.of();

        /** The name of the method being visited, for {@link #place()}. */
        private final String enclosingName;

        /** The source file the class names, for {@link #place()}. */
        private String sourceFile = "Unknown";

        /** The line in force, or {@code -1} before the first. */
        private int line = -1;

        /** {@return this visitor, for a class compiled from {@code file}} */
        SubstitutingMethodVisitor from(@org.jspecify.annotations.Nullable String file) {
            if (file != null) {
                this.sourceFile = file;
            }
            return this;
        }

        /** How many {@code poll()} calls this method has passed, counted as the analysis counts them. */
        private int polls;

        /** {@return this visitor, judging each {@code poll()} call by {@code verdicts}} */
        SubstitutingMethodVisitor withUncheckedPolls(List<Boolean> verdicts) {
            this.uncheckedPolls = verdicts;
            return this;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            justSubstituted = null;
            if (InterruptHandlerWeaver.isProbe(opcode, owner, name, descriptor)) {
                // The interrupt weaver's probe takes and leaves nothing and sits between a
                // receiver's load and its call, so what was just read is still what the call reads
                // (#2117 review): a predicate read through isDone() keeps its mark.
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            String receiver = nextInstruction();
            if (name.startsWith("lock") || name.startsWith("tryLock") || name.startsWith("acquire")) {
                monitorEntersAt.add(position);
            }
            if (receiver != null && descriptor.startsWith("()") && !descriptor.endsWith("V")) {
                justRead = receiver + "." + name + descriptor;
            }
            // A poll whose result the call site dereferences untested is the act of a
            // check-then-act, and takes the hook's Unchecked twin (#1278). Every poll() is counted,
            // substituted or not, as QueuePollAnalysis counts them.
            boolean uncheckedPoll = false;
            if (QueuePollAnalysis.isPoll(opcode, name, descriptor)) {
                uncheckedPoll = polls < uncheckedPolls.size() && uncheckedPolls.get(polls);
                polls++;
            }
            // Virtual and interface invocations only. A super.get() call is INVOKESPECIAL on
            // purpose: replacing it with a static that calls receiver.get() would re-dispatch
            // virtually, land back in the overriding subclass, and recurse until the stack ran
            // out. That is not hypothetical - it is what the corpus eval's PassiveExpiringMap
            // subject did, because a decorator that extends its own abstraction calls super on
            // every operation.
            if (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE) {
                for (Target target : targets) {
                    if (!target.isStatic()
                            && name.equals(target.methodName())
                            && descriptor.equals(target.callSiteDescriptor())
                            && ownerIsAssignable(owner, target)) {
                        String twin = uncheckedPoll && target.hasUncheckedTwin() ? "Unchecked" : "";
                        if (target.hasSynchronizedVariant() && enclosingMonitorLoadable()) {
                            // A queue offer or take: the enclosing method's own monitor goes on
                            // top of the call's arguments, as for the sleep below, and the
                            // variant takes it as its last parameter (#796). A synchronized
                            // method holds it by construction. Any other instance method passes
                            // this too, because a synchronized method that hands its queue call
                            // to a helper still holds it there, and the hook counts it only
                            // when it is held (#751).
                            loadEnclosingMonitor();
                            super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    target.hookOwnerInternalName(), target.synchronizedHookName() + twin,
                                    target.synchronizedHookDescriptor(), false);
                        } else {
                            callHook(target, twin);
                        }
                        if (target.castTo() != null) {
                            super.visitTypeInsn(Opcodes.CHECKCAST, target.castTo());
                        }
                        justSubstituted = target.hasDiscardVariant() || target.hasTestedVariant() ? target : null;
                        if (target.hasLoopBackEdgeHook()) {
                            boolean enclosed = trackCall();
                            loopTracked = target;
                            loopTrackedAt = position;
                            position++;
                            if (enclosed) {
                                // Through super, so the lookahead above still sees the call's
                                // result next: the inserted call takes and leaves nothing.
                                enclosedCallReturned(target);
                            }
                        }
                        return;
                    }
                }
            }
            // A static invocation. The owner is the row's own type or a subclass that inherits the
            // method: javac names the subclass where sleep(10) stands in a Thread subclass. No
            // receiver is on the stack, so the substitution is stack-shape-neutral for the same
            // reason the virtual one is, with one fewer thing to get wrong.
            if (opcode == Opcodes.INVOKESTATIC) {
                for (Target target : targets) {
                    if (target.isStatic()
                            && name.equals(target.methodName())
                            && descriptor.equals(target.callSiteDescriptor())
                            && inheritsStatic(owner, target)) {
                        // Inside a synchronized method the monitor is held and no instruction
                        // says so: ACC_SYNCHRONIZED is an access flag. The weaver knows,
                        // statically, so it names the monitor instead of asking - this for an
                        // instance method, the class for a static one - and the report names the
                        // method's own lock. FieldAccessWeaver also declares it to HeldLocks at
                        // the method's entry and returns (#822), which is what reaches the
                        // method's callees.
                        //
                        // One extra value on the stack, no branch and no exception handler, which
                        // is exactly what COMPUTE_MAXS without COMPUTE_FRAMES allows.
                        if (enclosingIsSynchronized && target.hasSynchronizedVariant()
                                && enclosingMonitorLoadable()) {
                            loadEnclosingMonitor();
                            super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    target.hookOwnerInternalName(), target.synchronizedHookName(),
                                    target.synchronizedHookDescriptor(), false);
                            return;
                        }
                        callHook(target, "");
                        // A static call whose result is the defect when dropped, which today is a
                        // root CompletableFuture, arms the same one-instruction lookahead a
                        // virtual one does.
                        justSubstituted = target.hasDiscardVariant() || target.hasTestedVariant() ? target : null;
                        return;
                    }
                }
            }
            Target enclosedHelper = null;
            if (loopHookTarget != null
                    && ((owner.equals(owningClassInternalName) && waitingMethods.contains(name + descriptor))
                    || reachesWaitingMethod(owner, name + descriptor, typePool, assignable))) {
                enclosedHelper = trackCall() ? loopHookTarget : null;
                loopTracked = loopHookTarget;
                loopTrackedAt = position;
                position++;
            } else if (loopHookTarget != null && (couldBeWovenLater(owner, owningClassInternalName)
                    || inheritedUnderTheOwnName(owner, name + descriptor))) {
                // Not resolvable now, which under load-time weaving usually means the callee's
                // class has not been loaded yet rather than that it does not wait (#715). Kept
                // until this method ends, and handed over only if the method turned out to have a
                // loop in it: a call with no backward jump anywhere near it can never produce a
                // mark, so remembering it would only cost strings.
                unresolvedCalls.add(name + descriptor);
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            if (enclosedHelper != null) {
                enclosedCallReturned(enclosedHelper);
            }
        }

        /** Calls the ordinary hook of {@code target}, with the place of the call where it takes one (#1828). */
        private void callHook(Target target, String twin) {
            String placed = target.placesTheCall() ? target.placedHookDescriptor() : null;
            if (placed != null) {
                super.visitLdcInsn(place());
            }
            super.visitMethodInsn(Opcodes.INVOKESTATIC, target.hookOwnerInternalName(),
                    target.hookMethodName() + twin, placed != null ? placed : target.hookDescriptor(), false);
        }

        /**
         * {@return where the call being visited is, in the form the library's {@code CallSites}
         * reads: {@code com.example.Orders#place(Orders.java:42)}} A class without debug information
         * gives {@code Unknown} and {@code -1}, as a stack frame of it would.
         */
        private String place() {
            return owningClassInternalName.replace('/', '.') + "#" + enclosingName
                    + "(" + sourceFile + ":" + line + ")";
        }

        /**
         * Pushes the enclosing method's own monitor: {@code this} for an instance method, the class
         * for a static one, which is only reached inside a {@code synchronized} method. One
         * reference on the stack, no branch, which the hook variant then consumes; only maxStack
         * grows.
         */
        private void loadEnclosingMonitor() {
            // Every caller asks enclosingMonitorLoadable() first.
            if (enclosingIsStatic) {
                super.visitLdcInsn(Type.getObjectType(owningClassInternalName));
            } else {
                super.visitVarInsn(Opcodes.ALOAD, 0);
            }
        }

        @Override
        public void visitInsn(int opcode) {
            Target discarded = justSubstituted;
            justSubstituted = null;
            nextInstruction();
            if ((opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) || opcode == Opcodes.ATHROW) {
                exitsAt.add(position);
                justLeft = true;
            } else if (opcode == Opcodes.MONITORENTER) {
                monitorEntersAt.add(position);
            }
            if (opcode == Opcodes.POP && discarded != null && discarded.hasDiscardVariant()) {
                // The instruction after a substituted offer is a POP exactly when the caller
                // discarded the boolean, which is the defect itself (#454). The hook takes the one
                // category-1 value the POP would have taken and returns nothing, so the frame
                // after it is the frame after the POP: no branch, no handler, no new frames.
                String placed = discarded.placesTheDiscard() ? discarded.placedHookDescriptor() : null;
                if (placed != null) {
                    super.visitLdcInsn(place());
                }
                super.visitMethodInsn(Opcodes.INVOKESTATIC, discarded.hookOwnerInternalName(),
                        discarded.discardHookName(),
                        placed != null ? placed : discarded.discardHookDescriptor(), false);
                return;
            }
            super.visitInsn(opcode);
        }

        // --- Everything below clears the lookahead and delegates. The list is every visit method
        //     MethodVisitor declares, minus the deprecated four-argument visitMethodInsn (which
        //     ASM routes through the five-argument one above) - and a test enumerates the class
        //     to keep it that way, because a method missing here is the stale-flag VerifyError.

        @Override
        public void visitParameter(String name, int access) {
            justSubstituted = null;
            super.visitParameter(name, access);
        }

        @Override
        public AnnotationVisitor visitAnnotationDefault() {
            justSubstituted = null;
            return super.visitAnnotationDefault();
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            justSubstituted = null;
            return super.visitAnnotation(descriptor, visible);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
            justSubstituted = null;
            return super.visitTypeAnnotation(typeRef, typePath, descriptor, visible);
        }

        @Override
        public void visitAnnotableParameterCount(int parameterCount, boolean visible) {
            justSubstituted = null;
            super.visitAnnotableParameterCount(parameterCount, visible);
        }

        @Override
        public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor, boolean visible) {
            justSubstituted = null;
            return super.visitParameterAnnotation(parameter, descriptor, visible);
        }

        @Override
        public void visitAttribute(Attribute attribute) {
            justSubstituted = null;
            super.visitAttribute(attribute);
        }

        @Override
        public void visitCode() {
            justSubstituted = null;
            super.visitCode();
        }

        /**
         * Whether the enclosing method's monitor can be pushed here: the class for a synchronized
         * static method, or {@code this} for an instance method while local 0 holds it, both as the
         * method's own stores and as the frame in force see it. A synchronized method whose frame
         * dropped this gets the plain hook, which a missing monitor only makes less precise.
         */
        private boolean enclosingMonitorLoadable() {
            return enclosingIsStatic ? enclosingIsSynchronized : thisIsLoadable && thisInFrame;
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            justSubstituted = null;
            switch (type) {
                case Opcodes.F_NEW, Opcodes.F_FULL -> {
                    frameLocals = numLocal;
                    thisInFrame = numLocal > 0 && local[0] instanceof String;
                }
                case Opcodes.F_APPEND -> frameLocals += numLocal;
                case Opcodes.F_CHOP -> {
                    frameLocals -= numLocal;
                    if (frameLocals <= 0) {
                        thisInFrame = false;
                    }
                }
                default -> { }
            }
            super.visitFrame(type, numLocal, local, numStack, stack);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            justSubstituted = null;
            nextInstruction();
            super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            justSubstituted = null;
            nextInstruction();
            if (opcode == Opcodes.ALOAD && loopHookTarget != null) {
                justRead = "v" + varIndex + "#" + storesByLocal.getOrDefault(varIndex, 0);
            } else if (opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
                storesByLocal.merge(varIndex, 1, Integer::sum);
            }
            if (varIndex == 0 && opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
                thisIsLoadable = false;
            }
            super.visitVarInsn(opcode, varIndex);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            justSubstituted = null;
            nextInstruction();
            super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            justSubstituted = null;
            String receiver = nextInstruction();
            if (opcode == Opcodes.GETSTATIC && loopHookTarget != null) {
                justRead = owner + "." + name;
            } else if (opcode == Opcodes.GETFIELD && receiver != null) {
                justRead = receiver + "." + owner + "." + name;
            }
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle, Object... bootstrapMethodArguments) {
            justSubstituted = null;
            nextInstruction();
            Target target = methodReferenceTarget(bootstrapMethodHandle, bootstrapMethodArguments);
            if (target == null) {
                super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle,
                        bootstrapMethodArguments);
                return;
            }
            Object[] redirected = bootstrapMethodArguments.clone();
            redirected[1] = new Handle(Opcodes.H_INVOKESTATIC, target.hookOwnerInternalName(),
                    target.hookMethodName(), target.hookDescriptor(), false);
            super.visitInvokeDynamicInsn(name, target.isStatic() ? descriptor
                            : capturingReceiverAs(descriptor,
                                    Type.getArgumentTypes(target.hookDescriptor())[0].getInternalName()),
                    bootstrapMethodHandle, redirected);
        }

        /**
         * {@return the table entry a method reference in this {@code invokedynamic} names, or {@code null}}
         *
         * <p>A method reference such as {@code builder::append} is not an {@code invokevirtual}.
         * javac emits an {@code invokedynamic} to {@code LambdaMetafactory} whose second bootstrap
         * argument is a handle to {@code StringBuilder.append(String)}, and the JVM makes the call
         * from a hidden class it spins at link time, which no agent can weave. So the call was
         * never observed, whatever the table said (#550). Replacing that handle with a static
         * handle to the hook moves the call back into view: the factory accepts a static
         * implementation whose first parameter is the receiver for both a bound reference
         * ({@code builder::append}, receiver captured) and an unbound one
         * ({@code StringBuilder::append}, receiver passed), and the hook's descriptor is the
         * matched call's with the receiver prepended, so the lambda's shape is unchanged.
         *
         * @param bootstrap the bootstrap method handle
         * @param arguments the bootstrap arguments as ASM decoded them
         */
        private @org.jspecify.annotations.Nullable Target methodReferenceTarget(Handle bootstrap,
                                                                               Object[] arguments) {
            Handle implementation = replaceableImplementation(bootstrap, arguments);
            return implementation == null ? null : targetForReference(implementation);
        }

        /**
         * {@return the table entry a method-reference handle names, or {@code null}}
         *
         * <p>The same matching as an invocation instruction: name and full descriptor, and an
         * owner assignable to the entry's type for a virtual or interface handle, or one that has the
         * method from that type for a static one.
         *
         * @param implementation the lambda factory's implementation handle
         */
        private @org.jspecify.annotations.Nullable Target targetForReference(Handle implementation) {
            int tag = implementation.getTag();
            boolean virtual = tag == Opcodes.H_INVOKEVIRTUAL || tag == Opcodes.H_INVOKEINTERFACE;
            boolean isStaticHandle = tag == Opcodes.H_INVOKESTATIC;
            if (!virtual && !isStaticHandle) {
                return null;
            }
            for (Target target : targets) {
                if (!implementation.getName().equals(target.methodName())
                        || !implementation.getDesc().equals(target.callSiteDescriptor())) {
                    continue;
                }
                if (virtual && !target.isStatic()
                        && ownerIsAssignable(implementation.getOwner(), target)) {
                    return target;
                }
                if (isStaticHandle && target.isStatic()
                        && inheritsStatic(implementation.getOwner(), target)) {
                    return target;
                }
            }
            return null;
        }

        private static boolean isConditionalJump(int opcode) {
            return (opcode >= Opcodes.IFEQ && opcode <= Opcodes.IF_ACMPNE)
                    || opcode == Opcodes.IFNULL
                    || opcode == Opcodes.IFNONNULL;
        }

        /**
         * {@return whether a conditional jump between {@code from} and {@code to} leaves past this
         * point, which is a while loop's own test jumping to its exit} (#1551). At a back-edge, a
         * target not yet visited lies beyond it; an {@code if} inside a do/while body jumps to a
         * label inside the body, which the back-edge has already passed.
         */
        private boolean hasExitTestBetween(int from, int to) {
            for (Map.Entry<Integer, Label> jump : conditionalJumpTargets.entrySet()) {
                int pos = jump.getKey();
                if (pos > from && pos < to && !labelsVisitedAt.containsKey(jump.getValue())) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasConditionalJumpBetween(int from, int to) {
            for (int pos : conditionalJumpsAt) {
                if (pos > from && pos < to) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@return whether a conditional back-edge closes a rotated predicate loop}
         *
         * <p>A compiler that rotates loops emits {@code goto test; body; test: if (...) goto
         * body}, so a correct {@code while} closes with the test itself and puts it after the
         * wait - the shape the goto half of the rule was written to refuse (#710). What tells the
         * two apart is the jump into the loop: a rotated loop reads its predicate before it runs
         * the body, so an unconditional {@code goto} sits immediately in front of the loop head
         * and lands on the test. A {@code do}/{@code while} falls straight into its body and has
         * no such jump, which is why it stays unmarked here as it does under javac.
         *
         * <p>The entry jump also has to land inside the loop, after the wait. A {@code break}
         * compiled in front of a {@code do}/{@code while} leaves a {@code goto} in front of the
         * loop head too, but one that jumps clear of the loop: its target is still ahead of the
         * reader and so has no recorded position, which is what tells the two apart. Every label
         * that does have one was visited before this back-edge, so being after the wait is the
         * whole of the range.
         *
         * @param headAt the position the back-edge target was visited at
         */
        private boolean closesRotatedLoop(int headAt) {
            Label entry = unconditionalJumpsAt.get(headAt - 1);
            if (entry == null) {
                return false;
            }
            Integer testAt = labelsVisitedAt.get(entry);
            return testAt != null && testAt > loopTrackedAt;
        }

        /**
         * {@return whether the conditional jump right in front of a do/while's head tests the
         * loop's own predicate before the first wait} (#1605)
         *
         * <p>Two shapes do. {@code if (done) return; do { wait(); } while (!done);} jumps onto the
         * loop's head on the same condition the back-edge repeats it on, and what falls through
         * leaves. {@code if (!done) { do { wait(); } while (!done); }} jumps past the whole loop,
         * whose end the back-edge has not reached yet, on the opposite condition. cache2k's
         * {@code Entry.waitForProcessing} is the first. The opcodes stand in for the predicate: a
         * guard on another condition, or an {@code if} that falls into the loop either way, waits
         * before it reads the predicate and stays unmarked, as an unguarded do/while does (#707).
         *
         * @param headAt         the position the back-edge target was visited at
         * @param backEdgeOpcode the back-edge's own conditional jump
         */
        private boolean guardsItsEntry(int headAt, int backEdgeOpcode) {
            // Only labels may stand between the guard and the head: a return inside a
            // synchronized block leaves a monitor exit and an exception-range label there.
            int guardAt = headAt - 1;
            while (guardAt >= 0 && labelPositions.contains(guardAt)) {
                guardAt--;
            }
            Label target = conditionalJumpTargets.get(guardAt);
            Integer guard = conditionalJumpOpcodes.get(guardAt);
            if (target == null || guard == null) {
                return false;
            }
            Integer landsAt = labelsVisitedAt.get(target);
            if (landsAt != null && landsAt > guardAt && landsAt <= headAt) {
                // It lands on the loop, or on straight-line code into it, such as the
                // `boolean interrupted = false` cache2k sets between its guard and its do.
                // Nothing but labels stands between the guard and the head, so landing there
                // runs straight into the loop.
                if (guard != backEdgeOpcode) {
                    return false;
                }
                for (int at = guardAt + 1; at <= landsAt; at++) {
                    if (exitsAt.contains(at)) {
                        return true; // what falls through the guard leaves
                    }
                }
                return false;
            }
            return !labelsVisitedAt.containsKey(target) && guard == inverse(backEdgeOpcode);
        }

        /**
         * {@return whether the loop reads one predicate before its first wait and again after each
         * wait, whichever test closes it} (#1725)
         *
         * <p>{@code if (done) return; for (;;) { wait(t); if (done) return; if (late) return; }} closes
         * with the deadline test, so the back-edge says nothing about {@code done}. Apache MINA
         * SSHD's {@code DefaultSshFuture.await0} is this shape. Unlike {@link #guardsItsEntry}, the
         * two tests must read the same field or call, not only use the same opcode. Anything that
         * could reach the wait past either test, or give up the monitor in between, is refused.
         *
         * @param headAt the position the back-edge target was visited at
         */
        private boolean readsItsPredicateAroundTheWait(int headAt) {
            for (int waitAt : trackedPositions) {
                if (waitAt > headAt && waitAt != loopTrackedAt) {
                    return false; // two waits: the tests would have to cover each
                }
            }
            for (int testAt : conditionalJumpReads.keySet()) {
                String predicate = testAt > loopTrackedAt ? staysWhile(testAt) : null;
                if (predicate != null && everyWakeupReaches(testAt)) {
                    for (int guardAt : conditionalJumpReads.keySet()) {
                        if (guardAt < headAt && predicate.equals(staysWhile(guardAt))
                                && everyEntryPasses(guardAt, headAt)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /**
         * {@return what must hold for a test not to leave, as its opcode and what it reads, or
         * {@code null} when neither way out of it leaves} A test leaves by jumping past this point,
         * or by falling into code that only leaves.
         */
        private @org.jspecify.annotations.Nullable String staysWhile(int testAt) {
            String tested = conditionalJumpReads.get(testAt);
            Label target = conditionalJumpTargets.get(testAt);
            Integer opcode = conditionalJumpOpcodes.get(testAt);
            if (tested == null || target == null || opcode == null) {
                return null;
            }
            Integer landsAt = labelsVisitedAt.get(target);
            if (landsAt == null) {
                return inverse(opcode) + tested;
            }
            boolean fallsIntoALeave = landsAt > testAt && labelsAfterALeave.contains(landsAt)
                    && everyJumpStaysWithin(testAt, testAt, landsAt - 1);
            return fallsIntoALeave ? opcode + tested : null;
        }

        /**
         * {@return whether every jump made after {@code from} and up to {@code to} lands after
         * {@code floor} and up to {@code to}, or past this point}
         */
        private boolean everyJumpStaysWithin(int from, int floor, int to) {
            for (Edge edge : edges) {
                Integer landsAt = labelsVisitedAt.get(edge.to());
                if (edge.from() > from && edge.from() <= to && landsAt != null
                        && (landsAt <= floor || landsAt > to)) {
                    return false;
                }
            }
            return true;
        }

        /** {@return whether a thread back from the wait cannot go round again without the test at {@code testAt}} */
        private boolean everyWakeupReaches(int testAt) {
            return everyJumpStaysWithin(loopTrackedAt, loopTrackedAt, testAt - 1)
                    && !handlerStartsBetween(testAt, position);
        }

        /** {@return whether the loop is entered only past the test at {@code guardAt}, with the monitor kept since} */
        private boolean everyEntryPasses(int guardAt, int headAt) {
            if (handlerStartsBetween(guardAt, headAt)) {
                return false;
            }
            for (Edge edge : edges) {
                Integer at = labelsVisitedAt.get(edge.to());
                if (edge.from() < guardAt && at != null && at > guardAt && at <= headAt) {
                    return false;
                }
            }
            for (int enterAt : monitorEntersAt) {
                if (enterAt > guardAt) {
                    return false;
                }
            }
            for (int waitAt : trackedPositions) {
                if (waitAt > guardAt && waitAt < headAt) {
                    return false;
                }
            }
            return true;
        }

        private boolean handlerStartsBetween(int from, int to) {
            for (Label handler : handlers) {
                Integer at = labelsVisitedAt.get(handler);
                if (at != null && at > from && at <= to) {
                    return true;
                }
            }
            return false;
        }

        /** Records where a switch may go: it always leaves the line. */
        private void switchInstruction(Label dflt, Label... labels) {
            nextInstruction();
            justLeft = true;
            edges.add(new Edge(position, dflt));
            for (Label label : labels) {
                edges.add(new Edge(position, label));
            }
        }

        /** Every instruction ends what the one before it left behind. {@return what was just read} */
        private @org.jspecify.annotations.Nullable String nextInstruction() {
            String read = justRead;
            justRead = null;
            justLeft = false;
            return read;
        }

        /** {@return the conditional jump that tests the opposite condition} */
        private static int inverse(int opcode) {
            if (opcode == Opcodes.IFNULL) {
                return Opcodes.IFNONNULL;
            }
            if (opcode == Opcodes.IFNONNULL) {
                return Opcodes.IFNULL;
            }
            // IFEQ..IF_ACMPNE come in pairs: IFEQ, IFNE; IFLT, IFGE; IFGT, IFLE; and so on.
            return (opcode - Opcodes.IFEQ) % 2 == 0 ? opcode + 1 : opcode - 1;
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            Target tested = justSubstituted;
            justSubstituted = null;
            String read = nextInstruction();
            if (tested != null && tested.hasTestedVariant() && opcode == Opcodes.IFNE) {
                // An IFNE right after the call jumps away on true, so the code it falls into runs
                // only on false: the caller wrote code for that case, which is it handling the
                // result (#1501). An IFEQ is the opposite, if (latch.await(..)) { work }, which
                // skips the work on a timeout and is the defect. The hook takes the boolean and
                // returns it, so the jump consumes what it would have: no branch, no frame.
                super.visitMethodInsn(Opcodes.INVOKESTATIC, tested.hookOwnerInternalName(),
                        tested.testedHookName(), tested.testedHookDescriptor(), false);
            }
            if (labelsVisitedAt.containsKey(label)) {
                sawBackwardJump = true;
            }
            Target tracked = loopTracked;
            if (tracked != null) {
                // A jump back to a label visited before the tracked call comes over it, and
                // marks a loop around a wait (#694). Two things have to hold for that loop to
                // be the predicate loop a correct wait belongs in, and each rules out one shape
                // that waits before it has ever read the predicate (#707):
                //
                //   - the back-edge is an unconditional goto. javac puts a while loop's test at
                //     the top and closes the loop with a goto; in do { wait(); } while (!ready)
                //     the back-edge is the test itself, a conditional jump. That is
                //     DoWhileWaitHandOffBean, the twin of LoopWaitHandOffBean.
                //   - a conditional jump stands between the loop's head and the wait, so the
                //     thread reads something before it blocks. A loop closed by continue has the
                //     goto but not that test. WaitLoopShapesSample.continueLoop, and
                //     endlessWait, which no fixture can run.
                //
                // A compiler that rotates loops closes a correct while with the test itself, so
                // the goto half would refuse it and report the wait. ECJ does exactly that, and
                // closesRotatedLoop is the third case: a conditional back-edge whose loop head is
                // entered by a goto that lands on the test (#710). javac and kotlinc 2.4.10 do
                // not rotate, so for them that case never fires.
                //
                // The hook goes in front of the jump and takes nothing, so a conditional jump
                // still finds its operands, no branch or frame is added, and it runs whether or
                // not the jump is taken.
                Integer visitedAt = labelsVisitedAt.get(label);
                // A conditional back-edge marks too when the loop's own exit test stands before
                // the wait: javac compiles while (!done) { wait(t); if (late) return; } with the
                // deadline test jumping straight back to the head, no goto (#1551). A do/while
                // has no such test before it waits; an if in its body jumps within the body.
                boolean judged = visitedAt != null && visitedAt < loopTrackedAt
                        && (opcode == Opcodes.GOTO
                                ? hasConditionalJumpBetween(visitedAt, loopTrackedAt)
                                        || readsItsPredicateAroundTheWait(visitedAt)
                                : isConditionalJump(opcode)
                                        && (hasExitTestBetween(visitedAt, loopTrackedAt)
                                                || closesRotatedLoop(visitedAt)
                                                || guardsItsEntry(visitedAt, opcode)
                                                || readsItsPredicateAroundTheWait(visitedAt)));
                Boolean settled = (enclosedOut == null && visitedAt != null) ? settledDecisions.get(label) : null;
                boolean marks = settled != null ? settled : judged;
                if (visitedAt != null && visitedAt < loopTrackedAt) {
                    loopDecisions.put(label, judged); // the last back-edge of the head has the final word
                }
                if (enclosedOut != null) {
                    // Every tracked call between the loop's head and this jump is inside it.
                    Set<Integer> inside = new HashSet<>();
                    if (judged) {
                        int head = java.util.Objects.requireNonNull(visitedAt);
                        for (int i = 0; i < trackedPositions.size(); i++) {
                            if (trackedPositions.get(i) > head) {
                                inside.add(i);
                            }
                        }
                        enclosedByHead.put(label, inside);
                    } else {
                        enclosedByHead.remove(label);
                    }
                }
                if (marks && enclosedOut == null) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, tracked.hookOwnerInternalName(),
                            tracked.loopBackEdgeHookName(), "()V", false);
                }
            }
            if (isConditionalJump(opcode)) {
                conditionalJumpsAt.add(position);
                conditionalJumpTargets.put(position, label);
                conditionalJumpOpcodes.put(position, opcode);
                boolean oneOperand = opcode <= Opcodes.IFLE || opcode >= Opcodes.IFNULL;
                if (oneOperand && read != null && read.indexOf('.') >= 0) { // a bare local is no shared state
                    conditionalJumpReads.put(position, read);
                }
                edges.add(new Edge(position, label));
                position++;
            } else if (opcode == Opcodes.GOTO) {
                unconditionalJumpsAt.put(position, label);
                edges.add(new Edge(position, label));
                justLeft = true;
                position++;
            }
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitLabel(Label label) {
            justSubstituted = null;
            justRead = null;
            if (justLeft) {
                labelsAfterALeave.add(position);
            }
            labelPositions.add(position);
            labelsVisitedAt.put(label, position);
            position++;
            super.visitLabel(label);
        }

        @Override
        public void visitLdcInsn(Object value) {
            justSubstituted = null;
            nextInstruction();
            super.visitLdcInsn(value);
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            justSubstituted = null;
            nextInstruction();
            storesByLocal.merge(varIndex, 1, Integer::sum);
            if (varIndex == 0) {
                thisIsLoadable = false;
            }
            super.visitIincInsn(varIndex, increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            justSubstituted = null;
            switchInstruction(dflt, labels);
            conditionalJumpsAt.add(position);
            position++;
            super.visitTableSwitchInsn(min, max, dflt, labels);
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            justSubstituted = null;
            switchInstruction(dflt, labels);
            conditionalJumpsAt.add(position);
            position++;
            super.visitLookupSwitchInsn(dflt, keys, labels);
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            justSubstituted = null;
            nextInstruction();
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
        }

        @Override
        public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
            justSubstituted = null;
            return super.visitInsnAnnotation(typeRef, typePath, descriptor, visible);
        }

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            justSubstituted = null;
            handlers.add(handler);
            super.visitTryCatchBlock(start, end, handler, type);
        }

        @Override
        public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
            justSubstituted = null;
            return super.visitTryCatchAnnotation(typeRef, typePath, descriptor, visible);
        }

        @Override
        public void visitLocalVariable(String name, String descriptor, String signature, Label start, Label end, int index) {
            justSubstituted = null;
            super.visitLocalVariable(name, descriptor, signature, start, end, index);
        }

        @Override
        public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath, Label[] start, Label[] end, int[] index, String descriptor, boolean visible) {
            justSubstituted = null;
            return super.visitLocalVariableAnnotation(typeRef, typePath, start, end, index, descriptor, visible);
        }

        @Override
        public void visitLineNumber(int line, Label start) {
            justSubstituted = null;
            this.line = line;
            super.visitLineNumber(line, start);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            justSubstituted = null;
            super.visitMaxs(maxStack, maxLocals);
        }

        @Override
        public void visitEnd() {
            justSubstituted = null;
            if (enclosedOut != null) {
                // Only the heads whose last back-edge still marks enclose anything (#1733).
                for (Map.Entry<Label, Set<Integer>> head : enclosedByHead.entrySet()) {
                    if (Boolean.TRUE.equals(loopDecisions.get(head.getKey()))) {
                        enclosedOut.addAll(head.getValue());
                    }
                }
            }
            if (sawBackwardJump && enclosedOut == null) {
                // Only now is it known that this method has a loop at all, which is what makes an
                // unresolved call worth remembering (#715). A dry replay hands nothing over.
                for (String signature : unresolvedCalls) {
                    StaleCallerRetransformer.recordUnresolvedCall(owningClassInternalName, signature);
                }
            }
            super.visitEnd();
        }

        /**
         * {@return whether the invocation's owner is a subtype of the target's receiver type}
         *
         * <p>An owner the pool cannot resolve is treated as not assignable: the call is left
         * untouched and simply not recorded, which can only lose an observation. Resolving is
         * name-based and never loads the class, the same constraint the field weaver's
         * volatile lookup documents.
         */
        private boolean ownerIsAssignable(String owner, Target target) {
            if (owner.charAt(0) == '[') {
                return false;
            }
            String key = owner + '>' + target.receiverType().getName();
            Boolean cached = assignable.get(key);
            if (cached != null) {
                return cached;
            }
            boolean answer;
            try {
                TypePool.Resolution resolution = typePool.describe(owner.replace('/', '.'));
                answer = resolution.isResolved()
                        && resolution.resolve().isAssignableTo(target.receiverType());
            } catch (RuntimeException resolutionFailed) {
                answer = false;
            }
            assignable.put(key, answer);
            return answer;
        }

        /**
         * {@return whether a static call that names {@code owner} runs the method of the target's type} The JVM takes the
         * first class up from {@code owner} that declares it. One that cannot be resolved answers no, as for a receiver.
         */
        private boolean inheritsStatic(String owner, Target target) {
            if (owner.equals(target.receiverType().getInternalName())) {
                return true;
            }
            if (!ownerIsAssignable(owner, target)) {
                return false;
            }
            String key = owner + "." + target.methodName() + target.callSiteDescriptor();
            Boolean cached = assignable.get(key);
            if (cached != null) {
                return cached;
            }
            boolean answer;
            try {
                TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
                while (type != null && !type.equals(target.receiverType()) && !declares(type, target)) {
                    TypeDescription.Generic above = type.getSuperClass();
                    type = above == null ? null : above.asErasure();
                }
                answer = target.receiverType().equals(type);
            } catch (RuntimeException resolutionFailed) {
                answer = false;
            }
            assignable.put(key, answer);
            return answer;
        }

        private static boolean declares(TypeDescription type, Target target) {
            for (MethodDescription method : type.getDeclaredMethods()) {
                if (method.getInternalName().equals(target.methodName())
                        && method.getDescriptor().equals(target.callSiteDescriptor())) {
                    return true;
                }
            }
            return false;
        }
    }
}
