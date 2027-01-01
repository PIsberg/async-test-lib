package se.deversity.asynctest.agent;

import com.example.agentfixture.AdaptedTaskSample;
import com.example.agentfixture.ConstructorReturnSample;
import com.example.agentfixture.FutureConstructionSample;
import com.example.agentfixture.OrderedMapConstructionSample;
import com.example.agentfixture.ReturnedFutureSample;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The construction hooks: every shape a class builds an ordered {@code LinkedHashMap} in still
 * verifies once woven, still builds the map in the order it asked for, and hands each map to the
 * hook once with that order (#807); and every constructor reports each return and each
 * {@code this(...)} delegation once, with {@code this} and its class (#791).
 *
 * <p>Loading a woven class verifies it, so a {@code DUP} or {@code ALOAD 0} inserted where the
 * stack or local 0 did not hold the new map fails here with a {@code VerifyError} rather than inside
 * somebody's test run.
 */
class ConstructionWeaverTest {

    /** A map the woven code built, with the order the hook saw it built in. */
    record Built(LinkedHashMap<?, ?> map, boolean accessOrder) {
    }

    /** What the woven code reported, in order. */
    public static final List<Built> BUILT = new CopyOnWriteArrayList<>();

    /** A constructor return or delegation the woven code reported. */
    record Event(String kind, Object instance, String declaringClass) {
    }

    /** The constructor events the woven code reported, in order. */
    public static final List<Event> EVENTS = new CopyOnWriteArrayList<>();

    /** The futures the woven code reported building, in order. */
    public static final List<CompletableFuture<?>> FUTURES = new CopyOnWriteArrayList<>();

    /** A future and the method the woven code said it was built in or returned from (#1741). */
    record Sited(CompletableFuture<?> future, String site) {
    }

    /** Futures built in a method that returns a future, with that method. */
    public static final List<Sited> BUILT_IN = new CopyOnWriteArrayList<>();

    /** Futures a method that returns a future returned, with that method. */
    public static final List<Sited> RETURNED = new CopyOnWriteArrayList<>();

    /** Tasks the woven code gave to a {@code FutureTask} with a value (#2299). */
    public static final List<Runnable> ADAPTED = new CopyOnWriteArrayList<>();

    /** Stands in for the library hooks, recording instead of reporting. */
    public static class Recorder {

        private static boolean pending;

        /**
         * @param task the task of the constructor call about to be made
         * @return what the constructor is to adapt, which is not {@code task} itself
         */
        public static Runnable futureTaskAround(Runnable task) {
            ADAPTED.add(task);
            return () -> task.run();
        }

        /**
         * @param accessOrder the order argument of the constructor call about to be made
         * @return {@code accessOrder}, unchanged
         */
        public static boolean linkedHashMapAccessOrder(boolean accessOrder) {
            pending = accessOrder;
            return accessOrder;
        }

        /**
         * @param map the map the woven code just built
         */
        public static void linkedHashMapConstructed(LinkedHashMap<?, ?> map) {
            BUILT.add(new Built(map, pending));
        }

        /**
         * @param instance       {@code this} of the returning constructor
         * @param declaringClass the class declaring it
         */
        public static void constructorReturned(Object instance, String declaringClass) {
            EVENTS.add(new Event("returned", instance, declaringClass));
        }

        /**
         * @param instance       {@code this} of the constructor that delegated
         * @param declaringClass the class declaring it
         */
        public static void constructorResumed(Object instance, String declaringClass) {
            EVENTS.add(new Event("resumed", instance, declaringClass));
        }

        /**
         * @param future the future the woven code just built
         */
        public static void completableFutureConstructed(CompletableFuture<?> future) {
            FUTURES.add(future);
        }

        /**
         * @param future the future the woven code just built
         * @param site   the method that built it, which returns a future
         */
        public static void completableFutureConstructedIn(CompletableFuture<?> future, String site) {
            BUILT_IN.add(new Sited(future, site));
        }

        /**
         * @param returned what the method is about to return
         * @param site     the method
         */
        public static void completableFutureReturned(Object returned, String site) {
            if (returned instanceof CompletableFuture<?> future) {
                RETURNED.add(new Sited(future, site));
            }
        }
    }

    @BeforeEach
    void clear() {
        BUILT.clear();
        EVENTS.clear();
        FUTURES.clear();
        BUILT_IN.clear();
        RETURNED.clear();
        ADAPTED.clear();
    }

    @Test
    @DisplayName("a FutureTask made of a task and a value adapts what the hook gives back (#2299)")
    void theTaskOfAFutureTaskGoesThroughTheHook() throws Exception {
        Class<?> sample = woven(AdaptedTaskSample.class);
        AtomicInteger ran = new AtomicInteger();
        Runnable task = ran::incrementAndGet;
        assertEquals("v", sample.getMethod("runs", Runnable.class, String.class).invoke(null, task, "v"));
        assertEquals("7 first", sample.getMethod("runsUnderOthers", long.class, Runnable.class, boolean.class)
                .invoke(null, 7L, task, true), "the operands beneath the call are untouched");
        assertEquals(2, ran.get());
        assertEquals(List.of(task, task), ADAPTED);

        Object named = woven(AdaptedTaskSample.Named.class).getConstructor(String.class, Runnable.class).newInstance("n", task);
        ((FutureTask<?>) named).run();
        assertEquals("n!", ((FutureTask<?>) named).get());
        assertEquals(3, ran.get());
        assertEquals(List.of(task, task, task), ADAPTED, "a superclass call hands its task over too");
    }

    @Test
    @DisplayName("a library without the hook for an adapted task gets the plain constructor call (#2299)")
    void theTaskHookIsOptional() throws Exception {
        Class<?> sample = new ByteBuddy()
                .redefine(AdaptedTaskSample.class)
                .visit(ConstructionWeaver.of(PlainRecorder.class))
                .make()
                .load(ConstructionWeaverTest.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
        AtomicInteger ran = new AtomicInteger();
        assertEquals("v", sample.getMethod("runs", Runnable.class, String.class)
                .invoke(null, (Runnable) ran::incrementAndGet, "v"), "or this throws NoSuchMethodError");
        assertEquals(1, ran.get());
    }

    @Test
    @DisplayName("a method that returns a future says where it built one and what it returns (#1741)")
    void aReturnedFutureIsReportedWithItsMethod() throws Exception {
        Class<?> sample = woven(ReturnedFutureSample.class);
        Object instance = sample.getConstructor().newInstance();
        assertEquals(1, FUTURES.size(), "the constructor returns no future, so the plain hook: " + FUTURES);
        Object kept = FUTURES.get(0);

        Object built = sample.getMethod("built").invoke(instance);
        assertEquals(1, BUILT_IN.size(), "" + BUILT_IN);
        assertSame(built, BUILT_IN.get(0).future());
        assertEquals(1, RETURNED.size(), "" + RETURNED);
        assertSame(built, RETURNED.get(0).future());
        assertEquals(BUILT_IN.get(0).site(), RETURNED.get(0).site(), "built and returned in the same method");
        assertTrue(BUILT_IN.get(0).site().contains("built"), BUILT_IN.get(0).site());
        assertEquals(1, FUTURES.size(), "no second report through the plain hook: " + FUTURES);

        sample.getMethod("held").invoke(instance);
        assertEquals(2, RETURNED.size(), "" + RETURNED);
        assertSame(kept, RETURNED.get(1).future());
        assertTrue(RETURNED.get(1).site().contains("held"), "a getter returns it from another method: "
                + RETURNED.get(1).site());

        Method stage = sample.getMethod("stage", boolean.class);
        assertSame(kept, stage.invoke(instance, true));
        Object fresh = stage.invoke(instance, false);
        assertEquals(4, RETURNED.size(), "every return of a method declared to return a future: " + RETURNED);
        assertSame(fresh, RETURNED.get(3).future());
        assertEquals(BUILT_IN.get(1).site(), RETURNED.get(3).site());
        assertEquals(RETURNED.get(2).site(), RETURNED.get(3).site(), "one method, one site");
    }

    @Test
    @DisplayName("a method returning Object reports its returns only once it has built a future (#1804)")
    void aFutureReturnedAsAnObjectIsReportedWithItsMethod() throws Exception {
        Class<?> sample = woven(ReturnedFutureSample.class);
        Object instance = sample.getConstructor().newInstance();

        Object built = sample.getMethod("builtAsObject").invoke(instance);
        assertEquals(1, BUILT_IN.size(), "" + BUILT_IN);
        assertEquals(1, RETURNED.size(), "" + RETURNED);
        assertSame(built, RETURNED.get(0).future());
        assertEquals(BUILT_IN.get(0).site(), RETURNED.get(0).site(), "built and returned in the same method");

        sample.getMethod("heldAsObject").invoke(instance);
        assertEquals(1, RETURNED.size(), "a method that builds no future carries no call: " + RETURNED);
    }

    @Test
    @DisplayName("a library without the return hooks gets the plain future hook only (#1741)")
    void theReturnHooksAreOptional() throws Exception {
        Class<?> sample = new ByteBuddy()
                .redefine(ReturnedFutureSample.class)
                .visit(ConstructionWeaver.of(PlainRecorder.class))
                .make()
                .load(ConstructionWeaverTest.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
        Object instance = sample.getConstructor().newInstance();
        assertTrue(sample.getMethod("built").invoke(instance) instanceof CompletableFuture<?>,
                "woven with calls only to hooks that exist, or this throws NoSuchMethodError");
    }

    /** The hooks of a library from before #1741. */
    public static class PlainRecorder {
        /** @param accessOrder the order @return it */
        public static boolean linkedHashMapAccessOrder(boolean accessOrder) {
            return accessOrder;
        }

        /** @param map the map */
        public static void linkedHashMapConstructed(LinkedHashMap<?, ?> map) {
        }

        /** @param instance this @param declaringClass its class */
        public static void constructorReturned(Object instance, String declaringClass) {
        }

        /** @param instance this @param declaringClass its class */
        public static void constructorResumed(Object instance, String declaringClass) {
        }

        /** @param future the future */
        public static void completableFutureConstructed(CompletableFuture<?> future) {
        }
    }

    @Test
    @DisplayName("every new CompletableFuture<>() is reported once, and a subclass's superclass call is not")
    void everyHandBuiltFutureIsReportedOnce() throws Exception {
        Class<?> sample = woven(FutureConstructionSample.class);

        Object built = sample.getMethod("built").invoke(null);
        assertTrue(FUTURES.isEmpty(), "built() returns a future, so the hook that names the method (#1741): " + FUTURES);
        assertEquals(1, BUILT_IN.size(), "one report: " + BUILT_IN);
        assertSame(built, BUILT_IN.get(0).future(), "the future itself");

        FUTURES.clear();
        sample.getMethod("discarded").invoke(null);
        assertEquals(1, FUTURES.size(), "a dropped future was still built: " + FUTURES);

        FUTURES.clear();
        List<?> both = (List<?>) sample.getMethod("nested").invoke(null);
        assertEquals(2, FUTURES.size(), "both futures in the arguments: " + FUTURES);
        assertSame(both.get(0), FUTURES.get(0));
        assertSame(both.get(1), FUTURES.get(1));

        FUTURES.clear();
        sample.getMethod("completed").invoke(null);
        assertTrue(FUTURES.isEmpty(), "a factory method builds no future by hand here: " + FUTURES);

        FUTURES.clear();
        woven(FutureConstructionSample.Child.class).getConstructor().newInstance();
        assertTrue(FUTURES.isEmpty(), "a subclass's superclass call is not a new future: " + FUTURES);
    }

    /** Asserts the woven code reported exactly {@code expected}, instances compared by identity. */
    private static void assertEvents(List<Event> expected, String what) {
        assertEquals(expected.size(), EVENTS.size(), what + ": " + EVENTS);
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).kind(), EVENTS.get(i).kind(), what + ", event " + i);
            assertSame(expected.get(i).instance(), EVENTS.get(i).instance(), what + ", event " + i);
            assertEquals(expected.get(i).declaringClass(), EVENTS.get(i).declaringClass(),
                    what + ", event " + i);
        }
    }

    @Test
    @DisplayName("each constructor return and delegation is reported once, with this and its class")
    void everyReturnAndDelegationIsReported() throws Exception {
        Class<?> sample = woven(ConstructorReturnSample.class);
        String name = ConstructorReturnSample.class.getName();

        Object plain = sample.getConstructor(int.class).newInstance(5);
        assertEvents(List.of(new Event("returned", plain, name)), "the return at the end");

        EVENTS.clear();
        Object early = sample.getConstructor(int.class).newInstance(-1);
        assertEvents(List.of(new Event("returned", early, name)), "an early return");

        EVENTS.clear();
        Object delegated = sample.getConstructor().newInstance();
        assertEvents(List.of(new Event("returned", delegated, name),
                        new Event("resumed", delegated, name),
                        new Event("returned", delegated, name)),
                "the callee returns, the caller resumes, then returns itself");

        EVENTS.clear();
        Object outer = sample.getConstructor(boolean.class).newInstance(true);
        assertEquals(4, EVENTS.size(), "the inner instance's return, then the delegation's three: "
                + EVENTS);
        assertEquals("returned", EVENTS.get(0).kind());
        assertEquals(1, sample.getField("value").get(EVENTS.get(0).instance()),
                "the instance built in the delegation's argument returns first");
        assertEvents(List.of(EVENTS.get(0), new Event("returned", outer, name),
                        new Event("resumed", outer, name), new Event("returned", outer, name)),
                "a new of the class in the arguments is not a delegation");
    }

    @Test
    @DisplayName("a subclass constructor reports with its own class")
    void aSubclassReportsItsOwnClass() throws Exception {
        Class<?> child = woven(ConstructorReturnSample.Child.class);

        Object instance = child.getConstructor().newInstance();

        assertEvents(List.of(new Event("returned", instance,
                        ConstructorReturnSample.Child.class.getName())),
                "only the subclass is woven here, and its return names it");
    }

    @Test
    @DisplayName("a constructor whose last frame has no locals still verifies once woven (#1984)")
    void aReturnReachedThroughAFrameWithNoLocalsIsLeftAlone() throws Exception {
        // javac never emits this; Armeria's build does: a final frame of locals=[] (valid for a bare
        // RETURN, where local 0 is TOP), so an inserted ALOAD 0 there fails verification.
        String name = "com/example/agentfixture/EmptyFrameReturn";
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null,
                "java/lang/Object", null);
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC,
                "<init>", "(I)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
        mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>",
                "()V", false);
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        mv.visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, 1);
        mv.visitJumpInsn(org.objectweb.asm.Opcodes.IFEQ, end);
        mv.visitInsn(org.objectweb.asm.Opcodes.NOP);
        mv.visitLabel(end);
        mv.visitFrame(org.objectweb.asm.Opcodes.F_FULL, 0, new Object[0], 0, new Object[0]);
        mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
        mv.visitMaxs(1, 2);
        mv.visitEnd();
        cw.visitEnd();

        Class<?> loaded = loadWoven(name, cw.toByteArray());

        // Loading verifies on first use: a VerifyError here is the defect.
        loaded.getConstructor(int.class).newInstance(1);
        loaded.getConstructor(int.class).newInstance(0);
    }

    @Test
    @DisplayName("a chop frame that drops this is followed too (#1984)")
    void aChopFrameThatDropsThisIsFollowed() throws Exception {
        String name = "com/example/agentfixture/ChopFrameReturn";
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null,
                "java/lang/Object", null);
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC,
                "<init>", "(I)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
        mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>",
                "()V", false);
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        mv.visitVarInsn(org.objectweb.asm.Opcodes.ILOAD, 1);
        mv.visitJumpInsn(org.objectweb.asm.Opcodes.IFEQ, end);
        mv.visitInsn(org.objectweb.asm.Opcodes.NOP);
        mv.visitLabel(end);
        mv.visitFrame(org.objectweb.asm.Opcodes.F_CHOP, 2, null, 0, null);
        mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
        mv.visitMaxs(1, 2);
        mv.visitEnd();
        cw.visitEnd();

        byte[] bytes = cw.toByteArray();
        Class<?> plain = new ClassLoader(ConstructionWeaverTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(name.replace('/', '.'), bytes, 0, bytes.length);
            }
        }.define();
        plain.getConstructor(int.class).newInstance(1);
        Class<?> loaded = loadWoven(name, bytes);

        loaded.getConstructor(int.class).newInstance(1);
        loaded.getConstructor(int.class).newInstance(0);
    }

    private static Class<?> loadWoven(String internalName, byte[] bytes) {
        String binary = internalName.replace('/', '.');
        net.bytebuddy.dynamic.ClassFileLocator locator = new net.bytebuddy.dynamic.ClassFileLocator.Compound(
                net.bytebuddy.dynamic.ClassFileLocator.Simple.of(binary, bytes),
                net.bytebuddy.dynamic.ClassFileLocator.ForClassLoader.ofSystemLoader());
        return new ByteBuddy()
                .redefine(net.bytebuddy.pool.TypePool.Default.of(locator).describe(binary).resolve(),
                        locator)
                .visit(ConstructionWeaver.of(Recorder.class))
                .make()
                .load(ConstructionWeaverTest.class.getClassLoader(),
                        ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();

    }

    private static Class<?> woven(Class<?> type) {
        return new ByteBuddy()
                .redefine(type)
                .visit(ConstructionWeaver.of(Recorder.class))
                .make()
                .load(ConstructionWeaverTest.class.getClassLoader(),
                        ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
    }

    /** {@return whether {@code map} moves a key it reads to the end, which only access order does} */
    @SuppressWarnings("unchecked")
    private static boolean relinksOnGet(Map<?, ?> map) {
        Map<String, String> strings = (Map<String, String>) map;
        strings.put("a", "1");
        strings.put("b", "2");
        strings.get("a");
        boolean moved = "b".equals(strings.keySet().iterator().next());
        strings.clear();
        return moved;
    }

    /** Asserts the woven code reported exactly {@code map}, built in {@code accessOrder}. */
    private static void assertOnly(Object map, boolean accessOrder, String what) {
        assertEquals(1, BUILT.size(), what + ": one report, got " + BUILT);
        assertSame(map, BUILT.get(0).map(), what + ": the map itself");
        assertEquals(accessOrder, BUILT.get(0).accessOrder(), what + ": its order");
    }

    @Test
    @DisplayName("every new LinkedHashMap(int, float, boolean) is reported once, with its order")
    void everyOrderedMapIsReportedOnce() throws Exception {
        Class<?> sample = woven(OrderedMapConstructionSample.class);

        Map<?, ?> lru = (Map<?, ?>) sample.getMethod("accessOrdered").invoke(null);
        assertOnly(lru, true, "a constant");
        assertEquals(true, relinksOnGet(lru), "the order argument reached the constructor intact");

        BUILT.clear();
        Map<?, ?> insertion = (Map<?, ?>) sample.getMethod("ordered", boolean.class)
                .invoke(null, false);
        assertOnly(insertion, false, "a value");
        assertEquals(false, relinksOnGet(insertion));

        BUILT.clear();
        sample.getMethod("discarded").invoke(null);
        assertEquals(1, BUILT.size(), "a dropped map was still built");

        BUILT.clear();
        Map<?, ?> outer = (Map<?, ?>) sample.getMethod("nested").invoke(null);
        assertEquals(2, BUILT.size(), "both nested maps, the inner one first");
        assertEquals(true, BUILT.get(0).accessOrder(), "the inner map is access-ordered");
        assertSame(outer, BUILT.get(1).map(), "the outer map completes last");
        assertEquals(false, BUILT.get(1).accessOrder(), "with its own order, not the inner one's");

        BUILT.clear();
        List<?> pair = (List<?>) sample.getMethod("besideAnUnorderedOne").invoke(null);
        assertOnly(pair.get(1), true,
                "a constructor that cannot set the order reports nothing and keeps the count");

        BUILT.clear();
        Map<?, ?> branched = (Map<?, ?>) sample.getMethod("withABranchInItsOrder",
                boolean.class, boolean.class).invoke(null, true, true);
        assertOnly(branched, true, "a branch inside the order argument");
    }

    @Test
    @DisplayName("a subclass reports this after its superclass call, once through a delegation")
    void aSubclassReportsItselfAfterItsSuperclassCall() throws Exception {
        Class<?> lru = woven(OrderedMapConstructionSample.LruSample.class);

        Map<?, ?> map = (Map<?, ?>) lru.getConstructor(boolean.class).newInstance(true);
        assertOnly(map, true, "this, once the superclass call initialised it");
        assertEquals(true, relinksOnGet(map));

        BUILT.clear();
        Map<?, ?> delegated = (Map<?, ?>) lru.getConstructor().newInstance();
        assertOnly(delegated, true,
                "a this(...) delegation reports nothing itself; the constructor it calls does");
    }

    @Test
    @DisplayName("a map built in a superclass call's arguments is reported before the subclass")
    void aMapInTheSuperclassCallsArgumentsIsReportedFirst() throws Exception {
        Class<?> sized = woven(OrderedMapConstructionSample.SizedFromAnother.class);

        Map<?, ?> map = (Map<?, ?>) sized.getConstructor().newInstance();

        assertEquals(2, BUILT.size(), "the argument's map, then the subclass instance");
        assertEquals(true, BUILT.get(0).accessOrder());
        assertSame(map, BUILT.get(1).map());
        assertEquals(false, BUILT.get(1).accessOrder());
    }

    @Test
    @DisplayName("a named module that cannot read the hooks is not woven")
    void aNamedModuleThatCannotReadTheHooksIsSkipped() {
        ConstructionWeaver weaver = ConstructionWeaver.of(Recorder.class);

        assertTrue(weaver.reachableFrom(null), "no module is an unnamed one");
        assertTrue(weaver.reachableFrom(ConstructionWeaverTest.class.getModule()),
                "an unnamed module reads every module");
        assertFalse(weaver.reachableFrom(Object.class.getModule()),
                "java.base reads no unnamed module, so every constructor of a class there would "
                        + "throw IllegalAccessError calling the hooks");
    }

    @Test
    @DisplayName("a hooks class without the construction hooks is refused when the visitor is built")
    void aMissingHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> ConstructionWeaver.of(Object.class),
                "a library without the hooks is a version skew, and weaving a call to a method "
                        + "that is not there would fail inside user code");
    }
}
