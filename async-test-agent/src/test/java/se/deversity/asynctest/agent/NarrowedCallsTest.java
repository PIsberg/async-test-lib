package se.deversity.asynctest.agent;

import com.example.agentfixture.InheritedStaticCalls;
import com.example.agentfixture.NarrowedCallShapes;
import com.example.agentfixture.NarrowedOverrides;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.AgentSharedInstanceHooks;
import se.deversity.asynctest.AgentSleepHooks;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A JDK type that overrides a woven method with a narrower parameter or return type is woven too, or excused by name.
 *
 * <p>The weaver matches an exact descriptor, and javac writes the one of the variable's own type: {@code submit} on a
 * {@code ForkJoinPool} returns a {@code ForkJoinTask}, so the row for {@code ExecutorService.submit} did not match it,
 * and its tasks ran unseen. As with a missing overload ({@link WovenOverloadCoverageTest}), nothing fails when that happens.
 */
class NarrowedCallsTest {

    /** Overrides that are not woven, by the start of their name, and why. */
    private static final Map<String, String> NOT_WOVEN = new LinkedHashMap<>();

    static {
        String locked = "each append takes the lock of the writer or buffer itself";
        for (String type : List.of("java.io.CharArrayWriter", "java.io.OutputStreamWriter", "java.io.PrintStream",
                "java.io.PrintWriter", "java.io.StringWriter", "java.io.Writer", "java.lang.StringBuffer")) {
            NOT_WOVEN.put(type + "#append(", locked);
        }
        NOT_WOVEN.put("java.nio.CharBuffer#append(", "no detector follows a CharBuffer");
        NOT_WOVEN.put("java.lang.StringBuilder#append(", "overloads, which WovenOverloadCoverageTest decides on");
        NOT_WOVEN.put("java.lang.classfile.", "a class file builder's elements are no callback the program waits in");
        NOT_WOVEN.put("java.util.stream.Sink$", "inside the JDK's streams");
        NOT_WOVEN.put("javax.print.", "attribute sets of a print job, which no detector is about");
        NOT_WOVEN.put("javax.script.", "a script engine's variables: java.scripting may be missing, and no row may need it");
        NOT_WOVEN.put("javax.tools.", "the compiler's own tasks, whose call() is no work of the program");
    }

    @Test
    @DisplayName("every narrower override of a woven JDK method is woven or excused with a reason")
    void everyNarrowerOverrideIsWovenOrExcused() throws IOException {
        Map<String, List<Method>> rows = new LinkedHashMap<>();
        for (String site : CollectionAccessWeaver.wovenCallSites()) {
            if (cameLaterThanThisJdk(site)) {
                continue;
            }
            Method woven = methodAt(site);
            if (!Modifier.isStatic(woven.getModifiers())) {
                rows.computeIfAbsent(woven.getName(), name -> new ArrayList<>()).add(woven);
            }
        }
        Set<String> missed = new TreeSet<>();
        for (Class<?> type : publicTypesOfTheJdk()) {
            for (Method override : type.getDeclaredMethods()) {
                if (override.isBridge() || !Modifier.isPublic(override.getModifiers())) {
                    continue;
                }
                List<Method> matching = rows.getOrDefault(override.getName(), List.of()).stream()
                        .filter(row -> row.getDeclaringClass().isAssignableFrom(type) && overrides(override, row)).toList();
                if (!matching.isEmpty() && matching.stream().noneMatch(row -> sameDescriptor(override, row))) {
                    missed.add(siteOf(override));
                }
            }
        }
        List<String> unused = NOT_WOVEN.keySet().stream()
                .filter(excuse -> missed.stream().noneMatch(site -> site.startsWith(excuse)))
                .filter(excuse -> Runtime.version().feature() >= 24 || !excuse.startsWith("java.lang.classfile.")).toList();
        missed.removeIf(site -> NOT_WOVEN.keySet().stream().anyMatch(site::startsWith));
        assertEquals(Set.of(), missed, "a call on a variable of this type is not followed. Add the type to"
                + " NarrowingTypes, or an excuse with its reason here");
        assertEquals(List.of(), unused, "excuses nothing");
    }

    private static boolean cameLaterThanThisJdk(String site) {
        int jdk = Runtime.version().feature();
        return jdk < 24 && site.equals("java.lang.Process#waitFor(java.time.Duration)")
                || jdk < 22 && site.startsWith("java.util.concurrent.ForkJoinTask#adaptInterruptible(java.lang.Runnable");
    }

    private static boolean overrides(Method override, Method row) {
        Class<?>[] narrow = override.getParameterTypes();
        Class<?>[] wide = row.getParameterTypes();
        if (Arrays.equals(narrow, wide)) {
            return true;
        }
        return narrow.length == wide.length
                && IntStream.range(0, wide.length).allMatch(i -> wide[i].isAssignableFrom(narrow[i]))
                && Arrays.stream(override.getDeclaringClass().getDeclaredMethods()).anyMatch(bridge -> bridge.isBridge()
                        && bridge.getName().equals(row.getName()) && Arrays.equals(bridge.getParameterTypes(), wide));
    }

    private static boolean sameDescriptor(Method one, Method other) {
        return one.getReturnType() == other.getReturnType() && Arrays.equals(one.getParameterTypes(), other.getParameterTypes());
    }

    private static List<Class<?>> publicTypesOfTheJdk() throws IOException {
        List<Path> files;
        try (Stream<Path> modules = Files.walk(FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules"))) {
            files = modules.filter(path -> path.getNameCount() > 3 && path.toString().endsWith(".class")).toList();
        }
        List<Class<?>> types = new ArrayList<>();
        for (Path file : files) {
            String name = file.subpath(2, file.getNameCount()).toString().replace('/', '.').replaceAll("\\.class$", "");
            try {
                Class<?> type = Class.forName(name, false, ClassLoader.getPlatformClassLoader());
                if (Modifier.isPublic(type.getModifiers()) && type.getModule().isExported(type.getPackageName())) {
                    types.add(type);
                }
            } catch (ClassNotFoundException | LinkageError unavailable) { // NOPMD - not a type a program can name here
                continue;
            }
        }
        return types;
    }

    private static Method methodAt(String site) {
        String owner = site.substring(0, site.indexOf('#'));
        String name = site.substring(site.indexOf('#') + 1, site.indexOf('('));
        try {
            Class<?> type = Class.forName(owner, false, ClassLoader.getPlatformClassLoader());
            Method found = null;
            for (Method method : type.getMethods()) {
                if (method.getName().equals(name) && siteOf(type, method).equals(site)
                        && (found == null || found.getReturnType().isAssignableFrom(method.getReturnType()))) {
                    found = method;
                }
            }
            if (found == null) {
                throw new AssertionError("no such method: " + site);
            }
            return found;
        } catch (ClassNotFoundException e) {
            throw new AssertionError(site, e);
        }
    }

    private static String siteOf(Method method) {
        return siteOf(method.getDeclaringClass(), method);
    }

    private static String siteOf(Class<?> owner, Method method) {
        return owner.getName() + "#" + method.getName()
                + Arrays.stream(method.getParameterTypes()).map(Class::getName).collect(Collectors.joining(", ", "(", ")"));
    }

    private static <T> DynamicType.Unloaded<T> woven(Class<T> type) {
        List<AsmVisitorWrapper> all = new ArrayList<>(CollectionAccessWeaver.substitutions(AgentCollectionHooks.class));
        all.addAll(CollectionAccessWeaver.sharedInstanceSubstitutions(AgentSharedInstanceHooks.class));
        all.addAll(CollectionAccessWeaver.concurrencySubstitutions(AgentConcurrencyUtilHooks.class));
        all.addAll(CollectionAccessWeaver.staticSubstitutions(AgentSleepHooks.class));
        return new ByteBuddy().redefine(type).visit(new AsmVisitorWrapper.Compound(all)).make();
    }

    /** {@return what each method of the woven {@code type} calls, casts and pops} */
    private static Map<String, List<String>> shapesOf(Class<?> type) {
        Map<String, List<String>> shapes = new LinkedHashMap<>();
        new ClassReader(woven(type).getBytes()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                List<String> shape = shapes.computeIfAbsent(name, method -> new ArrayList<>());
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean isInterface) {
                        shape.add(owner.substring(owner.lastIndexOf('/') + 1) + "." + method);
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        shape.add("cast " + type.substring(type.lastIndexOf('/') + 1));
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.POP) {
                            shape.add("pop");
                        }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String method, String desc, Handle bootstrap, Object... arguments) {
                        Handle called = (Handle) arguments[1];
                        shape.add("reference to " + called.getOwner().substring(called.getOwner().lastIndexOf('/') + 1) + "."
                                + called.getName());
                    }
                };
            }
        }, 0);
        return shapes;
    }

    @Test
    @DisplayName("a static method called through a subclass is the inherited one, unless the subclass has its own")
    void anInheritedStaticCallIsWoven() throws Exception {
        assertEquals(List.of("AgentSleepHooks.sleep"), shapesOf(InheritedStaticCalls.Worker.class).get("nap"));
        assertEquals(List.of("reference to AgentSleepHooks.sleep"),
                shapesOf(InheritedStaticCalls.Worker.class).get("napLater"));
        assertEquals(List.of("InheritedStaticCalls$Sleepless.sleep"), shapesOf(InheritedStaticCalls.Sleepless.class).get("nap"));
        assertEquals(List.of("InheritedStaticCalls$SleeplessToo.sleep"),
                shapesOf(InheritedStaticCalls.SleeplessToo.class).get("nap"));
        assertEquals(List.of("AgentSleepHooks.sleep", "InheritedStaticCalls$HalfSleepless.sleep"),
                shapesOf(InheritedStaticCalls.HalfSleepless.class).get("nap"), "one inherited, one its own");
        assertEquals(List.of("AgentSleepHooks.sleep"), shapesOf(InheritedStaticCalls.Sleeper.class).get("nap"),
                "its own takes something else");
        assertEquals(List.of("AgentConcurrencyUtilHooks.supplyAsync"), shapesOf(InheritedStaticCalls.Promise.class).get("later"));
        Class<?> worker = woven(InheritedStaticCalls.Worker.class).load(new ClassLoader(NarrowedCallsTest.class.getClassLoader()) { },
                ClassLoadingStrategy.Default.CHILD_FIRST).getLoaded();
        worker.getMethod("nap").invoke(null);
        ((InheritedStaticCalls.Nap) worker.getMethod("napLater").invoke(null)).take(1);
    }

    @Test
    @DisplayName("the hook's answer is cast to what the place of the call works with, and only when that is narrower")
    void theAnswerIsCast() {
        Map<String, List<String>> shapes = shapesOf(NarrowedCallShapes.class);
        assertEquals(List.of("AgentConcurrencyUtilHooks.submit", "cast ForkJoinTask"), shapes.get("submit"));
        assertEquals(List.of("AgentConcurrencyUtilHooks.submit", "cast ForkJoinTask",
                "AgentConcurrencyUtilHooks.submitResultDiscarded"), shapes.get("submitAndForget"));
        assertEquals(List.of("AgentCollectionHooks.mapKeySet", "cast ConcurrentHashMap$KeySetView"), shapes.get("keys"));
        assertEquals(List.of("AgentConcurrencyUtilHooks.put", "AgentConcurrencyUtilHooks.pollUnchecked", "cast Delayed",
                "Delayed.getDelay"), shapes.get("delayOfTheFirst").stream().filter(step -> !step.contains("Objects")).toList());
        assertEquals(List.of("AgentConcurrencyUtilHooks.poll", "cast Delayed", "Delayed.getDelay"), shapes.get("delayIfAny"));
        assertEquals(List.of("AgentSharedInstanceHooks.flip", "cast MappedByteBuffer"), shapes.get("flip"));
        assertEquals(List.of("AgentSharedInstanceHooks.iteratorNext", "cast Integer", "Integer.intValue"), shapes.get("next"));
        assertEquals(List.of("AgentCollectionHooks.mapRemove", "cast List", "pop", "AgentCollectionHooks.mapPut", "cast List",
                "pop", "AgentCollectionHooks.mapGet", "cast List"), shapes.get("replaceHeader"));
        assertEquals(List.of("AgentCollectionHooks.mapRemove"), shapes.get("removeHeader"), "inherited, so no row of its own");
    }

    private static <T> T newWoven(Class<? extends T> type) throws Exception {
        return woven(type).load(new ClassLoader(NarrowedCallsTest.class.getClassLoader()) { },
                ClassLoadingStrategy.Default.CHILD_FIRST).getLoaded().getConstructor().newInstance();
    }

    @Test
    @DisplayName("a class that overrides a method with narrower types is called once for a call of the wider one")
    @SuppressWarnings("unchecked")
    void anOverrideIsReachedThroughItsBridge() throws Exception {
        ExecutorService pool = newWoven(NarrowedOverrides.CountingPool.class);
        try {
            assertEquals(7, pool.submit(() -> 7).get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, pool.getClass().getField("submitted").getInt(pool));

        BlockingQueue<Delayed> queue = newWoven(NarrowedOverrides.CountingQueue.class);
        Delayed due = due(-3);
        queue.put(due);
        assertSame(due, queue.poll());
        assertEquals(1, queue.getClass().getField("put").getInt(queue));

        Map<String, String> map = newWoven(NarrowedOverrides.KeyedMap.class);
        map.put("a", "b");
        assertEquals(Set.of("a"), map.keySet());

        Iterator<Integer> numbers = newWoven(NarrowedOverrides.Numbers.class);
        assertEquals(1, numbers.next());
        assertEquals(2, numbers.next());
    }

    private static Delayed due(long delay) {
        return new Delayed() {
            @Override
            public long getDelay(TimeUnit unit) {
                return delay;
            }

            @Override
            public int compareTo(Delayed other) {
                return 0;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Object keysOf(Object reference, ConcurrentHashMap<String, String> map) {
        return ((Function<ConcurrentHashMap<String, String>, Object>) reference).apply(map);
    }

    @Test
    @DisplayName("a woven call returns what the JDK's own returns")
    void theProgramGetsTheSame() throws Exception {
        Class<?> calls = woven(NarrowedCallShapes.class).load(new ClassLoader(NarrowedCallsTest.class.getClassLoader()) { },
                ClassLoadingStrategy.Default.CHILD_FIRST).getLoaded();
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            Callable<Integer> task = () -> 7;
            assertEquals(7, ((ForkJoinTask<?>) calls.getMethod("submit", ForkJoinPool.class, Callable.class)
                    .invoke(null, pool, task)).get(10, TimeUnit.SECONDS));
            Runnable nothing = () -> { };
            calls.getMethod("submitAndForget", ForkJoinPool.class, Runnable.class).invoke(null, pool, nothing);
        } finally {
            pool.shutdownNow();
        }
        ConcurrentHashMap<String, String> map = new ConcurrentHashMap<>(Map.of("a", "b"));
        assertSame(map.keySet(), calls.getMethod("keys", ConcurrentHashMap.class).invoke(null, map));
        assertSame(map.keySet(), ((Supplier<?>) calls.getMethod("keysLater", ConcurrentHashMap.class).invoke(null, map)).get());
        assertSame(map.keySet(), keysOf(calls.getMethod("keysOfAny").invoke(null), map));
        assertEquals(-3L, calls.getMethod("delayOfTheFirst", DelayQueue.class, Delayed.class)
                .invoke(null, new DelayQueue<>(), due(-3)));
        assertEquals(1, calls.getMethod("next", PrimitiveIterator.OfInt.class).invoke(null, IntStream.of(1).iterator()));
    }
}
