package se.deversity.asynctest.agent;

import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import org.jspecify.annotations.Nullable;

/**
 * Lets the library read which field an {@code AtomicIntegerFieldUpdater} really swaps (#659, #668).
 *
 * <p>An updater bound before the agent attached never ran the woven binding call, so the library
 * resolves it from the updater itself: its target class and field offset, which live in private
 * fields of the JDK's implementation in {@code java.util.concurrent.atomic}. That needs the
 * package open to the module of the library copy doing the reading, and which copy that is depends
 * on the woven class: its call sites reach the {@code TelemetryRegistry} its own loader resolves.
 * So for each loader whose classes are woven, this resolves {@code TelemetryRegistry} through that
 * loader, exactly as the woven call sites will, and opens the package to that class's module and to
 * nothing else. That is the unnamed module of whichever loader defined the copy, which need not be
 * the woven loader or one of its ancestors (a sibling bundle loader, OSGi-style), or the named
 * module the copy sits in on a module path ({@code se.deversity.asynctest}).
 *
 * <p>The opening is per module, so every class in the library copy's module can reflect into
 * {@code java.util.concurrent.atomic} for the rest of the run, not only the class that reads it. On
 * a plain class path that module is the application loader's unnamed module, which also holds the
 * test classes; a finer grant does not exist. A woven loader that merely delegates to the library,
 * such as an isolated test classloader, is not opened. Nothing is opened unless field weaving is on,
 * the only mode whose spinlock hooks need it.
 *
 * <p>A woven class in a named module must also read the library's module for its woven call sites
 * to link, so such a module gets that read edge, and no access to {@code java.util.concurrent.atomic}.
 * The edge is given in every weaving mode ({@link #letRead}), not only under field weaving: the
 * collection, monitor and construction hooks and the accessor Advice all call the library too, and
 * the JVM's own edge for a transformed class reaches only the unnamed module of the agent's loader,
 * which is not where the library sits on a module path or in a sibling loader (#862).
 *
 * <p>The bound: a loader that cannot resolve {@code TelemetryRegistry} at all (a bundle that
 * reaches the library only through a thread context loader or a service lookup) opens nothing, and
 * its woven call sites could not link to the library either. A loader whose delegation changes
 * after its first woven class is not followed: the answer is taken once per loader.
 *
 * <p>In every mode, not only under field weaving, the same module also gets
 * {@code java.util.concurrent.locks}, so the library can read which thread owns a
 * {@code ReentrantLock} at analysis instead of judging its holder by name (#855). That read is
 * analysis-time only and needs nothing woven.
 *
 * <p>Under collection weaving the same module also gets {@code java.util}, so the library can read
 * the private {@code mutex} a {@code Collections.synchronized*} wrapper locks on, and judge an
 * iteration of a synchronized set or collection it did not see being made against its real lock,
 * a map's view guarded by the map included (#996); and {@code java.io}, so it can read the reading
 * end a {@code PipedOutputStream} writes into and pair a woven write with its pipe (#994); and
 * {@code java.util.concurrent}, so a woven {@code CyclicBarrier.await} can take the barrier's own
 * lock and read the generation it is arriving in, which keys its happens-before edge (#1246); and
 * {@code sun.nio.ch}, so a woven {@code FileChannel.lock} can read the file a channel was opened on,
 * which the public API does not expose (#2188).
 *
 * <p>In every mode the same module also gets the {@code pool2.impl} package of each named module that
 * holds a commons-pool2, {@code org.apache.commons.pool2} since 2.12.0 or a repackaged copy, so the
 * library can ask a pool whether an object is back before it reports a use of it (#2211). The modules
 * are looked up in the boot layer and in the woven class's own, which needs no pool class loaded.
 *
 * <p>Failure is silent, like {@link AtomicFieldRegistry}: without the opening an updater bound
 * before the attach stays unresolved and its spinlock undeclared, and a lock's owner is judged by
 * name, both of which report rather than hide, while an exception here would cost a class its
 * weaving or abort JVM startup from premain.
 */
final class UpdaterAccess {

    private static final String ATOMIC_PACKAGE = "java.util.concurrent.atomic";

    private static final String LOCKS_PACKAGE = "java.util.concurrent.locks";

    private static final String UTIL_PACKAGE = "java.util";

    private static final String IO_PACKAGE = "java.io";

    private static final String CONCURRENT_PACKAGE = "java.util.concurrent";

    private static final String NIO_CHANNEL_IMPL_PACKAGE = "sun.nio.ch";

    /** The tail of the package commons-pool2 and its repackaged copies keep their pools in. */
    private static final String POOL_IMPL_TAIL = ".pool2.impl";

    /**
     * The library class every woven hook call goes through. Named, not referenced as a class
     * literal: it must be resolved through each woven loader, never through the agent's own.
     */
    private static final String LIBRARY_ENTRY = "se.deversity.asynctest.telemetry.TelemetryRegistry";

    /** The stdlib package holding {@code BaseContinuationImpl.invokeSuspend}, which the coroutine hook calls. */
    private static final String COROUTINE_INTERNAL_PACKAGE = "kotlin.coroutines.jvm.internal";

    /** The library class the woven {@code resumeWith} calls, by name for the same reason. */
    private static final String COROUTINE_HOOKS = "se.deversity.asynctest.AgentCoroutineHooks";

    /** Loaders already handled, weakly, so a discarded test classloader is not retained. */
    private static final Set<ClassLoader> HANDLED =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /** Named woven modules already given their read edge, weakly for the same reason. */
    private static final Set<Module> READING =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private UpdaterAccess() {
    }

    /**
     * Opens {@code java.util.concurrent.atomic} to the module of the library copy {@code loader}
     * resolves.
     *
     * @param inst   the agent's instrumentation
     * @param loader the loader of a class about to be woven; {@code null} (bootstrap) opens nothing
     */
    static void openTo(Instrumentation inst, @Nullable ClassLoader loader) {
        openTo(inst, loader, null, true, true);
    }

    /**
     * Opens {@code java.util.concurrent.locks} and, when {@code atomic}, {@code
     * java.util.concurrent.atomic} to the module of the library copy {@code loader} resolves and,
     * when {@code woven} is a named module, lets it read that copy's module.
     *
     * @param inst   the agent's instrumentation
     * @param loader the loader of a class about to be woven; {@code null} (bootstrap) opens nothing
     * @param woven  the module of that class, or {@code null} when not known
     * @param atomic whether field weaving is on, the one mode whose spinlock hooks read updaters
     * @param util   whether collection weaving is on, the one mode whose iteration, pipe and
     *               barrier hooks read a synchronized wrapper's mutex, a piped writer's sink and a
     *               barrier's lock and generation
     */
    static void openTo(Instrumentation inst, @Nullable ClassLoader loader, @Nullable Module woven,
                       boolean atomic, boolean util) {
        if (loader == null) {
            return;
        }
        letRead(inst, loader, woven);
        if (HANDLED.contains(loader)) {
            return;
        }
        // The loader is marked only afterwards: marking it first would let a concurrent transform
        // of another class in the same loader skip the opening and run woven code before it
        // landed. Opening twice is harmless; an updater resolved too early would stay unresolved
        // for the rest of the run.
        try {
            // Loads without initialising, through the same delegation the woven call sites use, so
            // the module found is the one whose SpinLocks will do the reading.
            Module library = Class.forName(LIBRARY_ENTRY, false, loader).getModule();
            Module javaBase = Object.class.getModule();
            Map<String, Set<Module>> opens = new java.util.HashMap<>();
            if (!javaBase.isOpen(LOCKS_PACKAGE, library)) {
                opens.put(LOCKS_PACKAGE, Set.of(library));
            }
            if (atomic && !javaBase.isOpen(ATOMIC_PACKAGE, library)) {
                opens.put(ATOMIC_PACKAGE, Set.of(library));
            }
            if (util && !javaBase.isOpen(UTIL_PACKAGE, library)) {
                opens.put(UTIL_PACKAGE, Set.of(library));
            }
            if (util && !javaBase.isOpen(IO_PACKAGE, library)) {
                opens.put(IO_PACKAGE, Set.of(library));
            }
            if (util && !javaBase.isOpen(CONCURRENT_PACKAGE, library)) {
                opens.put(CONCURRENT_PACKAGE, Set.of(library));
            }
            if (util && !javaBase.isOpen(NIO_CHANNEL_IMPL_PACKAGE, library)) {
                opens.put(NIO_CHANNEL_IMPL_PACKAGE, Set.of(library));
            }
            if (!opens.isEmpty()) {
                inst.redefineModule(javaBase, Set.of(), Map.of(), opens, Set.of(), Map.of());
            }
            openPools(inst, library, ModuleLayer.boot());
        } catch (ClassNotFoundException | RuntimeException | LinkageError e) { // NOPMD - see the class javadoc
            // Unresolved updaters report rather than hide; see the class javadoc.
        }
        HANDLED.add(loader);
    }

    /** Opens the {@code pool2.impl} package of every module in {@code layer} and its parents to {@code library} (#2211). */
    private static void openPools(Instrumentation inst, Module library, ModuleLayer layer) {
        for (Module module : layer.modules()) {
            for (String name : module.getPackages()) {
                if (name.endsWith(POOL_IMPL_TAIL) && !module.isOpen(name, library)) {
                    inst.redefineModule(module, Set.of(), Map.of(), Map.of(name, Set.of(library)), Set.of(), Map.of());
                }
            }
        }
        for (ModuleLayer parent : layer.parents()) {
            if (parent != ModuleLayer.boot()) { // NOPMD CompareObjectsWithEquals - one boot layer, done by the caller
                openPools(inst, library, parent);
            }
        }
    }

    /**
     * Readies kotlin stdlib's module for the coroutine step hook (#1468), and says whether it is ready.
     *
     * <p>The woven {@code BaseContinuationImpl.resumeWith} calls the hook, which opens the protected
     * {@code invokeSuspend} with {@code setAccessible} to call it through a handle. An unnamed module
     * allows both. A named one, {@code kotlin.stdlib} on a module path, reads only what it requires
     * and exports {@code kotlin.coroutines.jvm.internal} without opening it, so it gets a read edge
     * to the hook's module and that one package opened to it, and to nothing else.
     *
     * @param inst   the agent's instrumentation
     * @param loader the loader of {@code BaseContinuationImpl}
     * @param stdlib its module, or {@code null} when not known
     * @return whether the hook can run there; {@code false} leaves the class unwoven, as every
     *         coroutine would otherwise fail in the hook
     */
    static boolean openCoroutineSteps(Instrumentation inst, @Nullable ClassLoader loader,
                                      @Nullable Module stdlib) {
        if (stdlib == null || !stdlib.isNamed()) {
            return true;
        }
        if (loader == null) {
            return false;
        }
        try {
            Module library = Class.forName(COROUTINE_HOOKS, false, loader).getModule();
            if (!stdlib.canRead(library) || !stdlib.isOpen(COROUTINE_INTERNAL_PACKAGE, library)) {
                // Either applies both or throws (an unmodifiable module), which the catch refuses.
                inst.redefineModule(stdlib, Set.of(library), Map.of(),
                        Map.of(COROUTINE_INTERNAL_PACKAGE, Set.of(library)), Set.of(), Map.of());
            }
            return true;
        } catch (ClassNotFoundException | RuntimeException | LinkageError e) { // NOPMD - see the class javadoc
            // Unwoven, the class runs as it would without the agent: no step is marked.
            return false;
        }
    }

    /**
     * Lets {@code woven}, when it is a named module, read the module of the library copy
     * {@code loader} resolves, which its woven call sites link to, and opens the {@code pool2.impl}
     * packages of that module's layer to it (#2211). Both are done once for each woven module, not for each
     * loader: one loader can define modules of several layers.
     *
     * @param inst   the agent's instrumentation
     * @param loader the loader of a class about to be woven; {@code null} (bootstrap) does nothing
     * @param woven  the module of that class, or {@code null} when not known
     */
    static void letRead(Instrumentation inst, @Nullable ClassLoader loader, @Nullable Module woven) {
        if (loader == null || woven == null || !woven.isNamed() || READING.contains(woven)) {
            return;
        }
        try {
            Module library = Class.forName(LIBRARY_ENTRY, false, loader).getModule();
            if (!woven.canRead(library)) {
                inst.redefineModule(woven, Set.of(library), Map.of(), Map.of(), Set.of(), Map.of());
            }
            ModuleLayer layer = woven.getLayer();
            if (layer != null && layer != ModuleLayer.boot()) { // NOPMD CompareObjectsWithEquals - openTo does the one boot layer
                openPools(inst, library, layer);
            }
        } catch (ClassNotFoundException | RuntimeException | LinkageError e) { // NOPMD - see the class javadoc
            // A call site that cannot link fails in the woven class, as it would without the agent
            // trying; an exception here would cost the class its weaving or abort premain.
        }
        READING.add(woven);
    }
}
