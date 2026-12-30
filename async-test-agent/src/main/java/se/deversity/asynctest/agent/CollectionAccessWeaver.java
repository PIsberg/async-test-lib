package se.deversity.asynctest.agent;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.dynamic.ClassFileLocator;

import se.deversity.asynctest.agent.SubstitutionTable.Entry;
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
 * failed to instrument with a {@code StringIndexOutOfBoundsException}. {@link SubstitutingMethodVisitor} rewrites the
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
 * <h2>Where the rest is (#2333)</h2>
 *
 * <p>This class is what the agent calls: one method for each hook class, which binds a table to it. The rows are in
 * {@link CollectionSubstitutionTable}, {@link SharedInstanceSubstitutionTable}, {@link ConcurrencyUtilSubstitutionTable},
 * {@link IoCloseSubstitutionTable} and {@link ThreadSubstitutionTable}, and {@link SubstitutionTable} resolves them against the
 * library. {@link SubstitutionWrapper} applies a resolved table to a class, {@link SubstitutingMethodVisitor} to a method.
 * {@link WaitingMethods} knows which calls end in a wait.
 *
 * @since 1.9.8
 */
@AIContract(reason = "The hook class name and the method names here are the other half of AgentCollectionHooks and AgentLockHooks: they are matched by erased signature at weave time, so renaming a hook or changing a parameter type breaks weaving with a NoSuchMethodError inside user code rather than at compile time. What a substitution may do to the stack is the contract of SubstitutingMethodVisitor. Collection weaving is opt-in (collections=true) because it instruments every listed call in every matched class.")
final class CollectionAccessWeaver {

    /** The library-side class the substituted collection calls land in. */
    private static final String HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentCollectionHooks";

    /** The library-side class the substituted lock calls land in. */
    private static final String LOCK_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentLockHooks";

    /** The library-side class holding the shared-instance hooks. */
    private static final String SHARED_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentSharedInstanceHooks";

    /** The library-side class holding the coordination-primitive hooks. */
    private static final String CONCURRENCY_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentConcurrencyUtilHooks";

    /** The library-side class holding the static-call hooks. */
    private static final String STATIC_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentSleepHooks";

    /** The library-side class holding the wait/notify hooks and the loop back-edge hook. */
    private static final String MONITOR_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentMonitorHooks";

    /** The library-side class holding the explicit-GC hook. */
    private static final String GC_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentGcHooks";

    private static final String IO_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentIoHooks";

    /** The library-side class holding the zip operation and close hooks (#2180). */
    private static final String CLOSE_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentCloseHooks";

    /** The library-side class holding the fork and join hooks (#2290). */
    private static final String FORK_JOIN_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentForkJoinHooks";

    /** The library-side class holding what a {@code FutureTask} subclass says as it is made done. */
    private static final String FUTURE_TASK_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentFutureTaskHooks";

    /** The library-side class holding the thread start and daemon hooks. */
    private static final String THREAD_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentThreadHooks";

    /** What {@code Headers} of the JDK's HTTP server declares itself (#2309). */
    private static final String HTTP_HEADERS_HOOKS = SubstitutionTable.LIBRARY_ROOT + "AgentHttpHeadersHooks";

    private CollectionAccessWeaver() {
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
                sites.add(SubstitutionTable.siteOf(entry));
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
        tables.put("ENTRIES", CollectionSubstitutionTable.ENTRIES);
        tables.put("LOCK_ENTRIES", ThreadSubstitutionTable.LOCK_ENTRIES);
        tables.put("SHARED_INSTANCE_ENTRIES", SharedInstanceSubstitutionTable.SHARED_INSTANCE_ENTRIES);
        tables.put("CONCURRENCY_ENTRIES", ConcurrencyUtilSubstitutionTable.CONCURRENCY_ENTRIES);
        tables.put("MONITOR_ENTRIES", ThreadSubstitutionTable.MONITOR_ENTRIES);
        tables.put("STATIC_ENTRIES", ThreadSubstitutionTable.STATIC_ENTRIES);
        tables.put("GC_ENTRIES", ThreadSubstitutionTable.GC_ENTRIES);
        tables.put("THREAD_ENTRIES", ThreadSubstitutionTable.THREAD_ENTRIES);
        tables.put("IO_ENTRIES", IoCloseSubstitutionTable.IO_ENTRIES);
        tables.put("CLOSE_ENTRIES", IoCloseSubstitutionTable.CLOSE_ENTRIES);
        tables.put("FORK_JOIN_ENTRIES", ComputeWeaver.CALLS);
        tables.put("HTTP_HEADERS_ENTRIES", SharedInstanceSubstitutionTable.HTTP_HEADERS_ENTRIES);
        return tables;
    }

    /**
     * {@return the collection substitutions, as one visitor over the whole table}
     *
     * @param hooks the class holding the hook methods, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> substitutions(Class<?> hooks) {
        return List.of(new SubstitutionWrapper(SubstitutionTable.targets(CollectionSubstitutionTable.ENTRIES, hooks), true));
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
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(ThreadSubstitutionTable.LOCK_ENTRIES, lockHooks)));
    }

    /**
     * {@return the shared-instance substitutions, in table order}
     *
     * @param sharedHooks the class holding the shared-instance hooks, resolved in the weaving
     *                    class loader
     */
    static List<AsmVisitorWrapper> sharedInstanceSubstitutions(Class<?> sharedHooks) {
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(SharedInstanceSubstitutionTable.SHARED_INSTANCE_ENTRIES, sharedHooks)));
    }

    /**
     * {@return the coordination-primitive substitutions, in table order}
     *
     * @param concurrencyHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> concurrencySubstitutions(Class<?> concurrencyHooks) {
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(ConcurrencyUtilSubstitutionTable.CONCURRENCY_ENTRIES, concurrencyHooks)));
    }

    /**
     * {@return the static-call substitutions, in table order}
     *
     * @param staticHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> staticSubstitutions(Class<?> staticHooks) {
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(ThreadSubstitutionTable.STATIC_ENTRIES, staticHooks)));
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
        return List.of(new SubstitutionWrapper(SubstitutionTable.targets(ThreadSubstitutionTable.GC_ENTRIES, gcHooks)));
    }

    /**
     * {@return the wait/notify substitutions}
     *
     * @param monitorHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> monitorSubstitutions(Class<?> monitorHooks) {
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(ThreadSubstitutionTable.MONITOR_ENTRIES, monitorHooks)));
    }

    /**
     * {@return the waits a controlled schedule needs when the monitor table is not woven}
     *
     * @param monitorHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> waitSubstitutions(Class<?> monitorHooks) {
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(ThreadSubstitutionTable.WAIT_ENTRIES, monitorHooks)));
    }

    /**
     * {@return the thread start/daemon substitutions, and the marking of threads a woven class
     * constructs, which gives a missing daemon decision its meaning (#737)}
     *
     * @param threadHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> threadSubstitutions(Class<?> threadHooks) {
        return List.of(new SubstitutionWrapper(SubstitutionTable.targets(ThreadSubstitutionTable.THREAD_ENTRIES, threadHooks)),
                ThreadConstructionWeaver.of(threadHooks));
    }

    /**
     * {@return the blocking I/O substitutions (#2185), and the bracketing of the constructors that open a file (#2238)}
     *
     * @param ioHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> ioSubstitutions(Class<?> ioHooks) {
        return List.of(new SubstitutionWrapper(SubstitutionTable.targets(IoCloseSubstitutionTable.IO_ENTRIES, ioHooks)),
                FileOpenWeaver.of(ioHooks));
    }

    /**
     * {@return the zip operation and close substitutions (#2180)}
     *
     * @param closeHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> closeSubstitutions(Class<?> closeHooks) {
        return List.of(new SubstitutionWrapper(
                SubstitutionTable.targets(IoCloseSubstitutionTable.CLOSE_ENTRIES, closeHooks)));
    }

    /**
     * {@return the fork/join substitutions, as one visitor over the whole table}
     *
     * @param forkJoinHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> forkJoinSubstitutions(Class<?> forkJoinHooks) {
        return List.of(new SubstitutionWrapper(SubstitutionTable.targets(ComputeWeaver.CALLS, forkJoinHooks)));
    }

    /**
     * {@return the substitutions of what {@code Headers} declares itself (#2309), none where the JDK lacks it}
     *
     * @param httpHeadersHooks the class holding the hooks, resolved in the weaving class loader
     */
    static List<AsmVisitorWrapper> httpHeadersSubstitutions(Class<?> httpHeadersHooks) {
        return SharedInstanceSubstitutionTable.HTTP_HEADERS_ENTRIES.isEmpty() ? List.of()
                : List.of(new SubstitutionWrapper(SubstitutionTable.targets(
                        SharedInstanceSubstitutionTable.HTTP_HEADERS_ENTRIES, httpHeadersHooks)));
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

    /** {@return the hook class name the substituted wait/notify calls land in} */
    static String monitorHooksClassName() {
        return MONITOR_HOOKS;
    }

    /** {@return the hook class name the substituted System.gc() calls land in} */
    static String gcHooksClassName() {
        return GC_HOOKS;
    }

    /** {@return the hook class name the substituted blocking I/O calls land in} */
    static String ioHooksClassName() {
        return IO_HOOKS;
    }

    /** {@return the hook class name the substituted zip operations and closes land in} */
    static String closeHooksClassName() {
        return CLOSE_HOOKS;
    }

    /** {@return the hook class name the forks and joins land in} */
    static String forkJoinHooksClassName() {
        return FORK_JOIN_HOOKS;
    }

    /** {@return the hook class name the calls {@link FutureTaskDoneWeaver} weaves land in} */
    static String futureTaskHooksClassName() {
        return FUTURE_TASK_HOOKS;
    }

    /** {@return the hook class name the substituted thread calls land in} */
    static String threadHooksClassName() {
        return THREAD_HOOKS;
    }

    /** {@return the hook class name the calls that {@code Headers} declares itself land in} */
    static String httpHeadersHooksClassName() {
        return HTTP_HEADERS_HOOKS;
    }
}
