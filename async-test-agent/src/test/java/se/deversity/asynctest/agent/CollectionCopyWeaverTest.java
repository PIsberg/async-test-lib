package se.deversity.asynctest.agent;

import com.example.agentfixture.CollectionCopySample;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every shape a collection is copied in still verifies once woven, and each copy is handed to the hooks once, with its
 * source (#2374). Loading a woven class verifies it, so a stack that is not as the weaver took it to be fails here with
 * a {@code VerifyError} rather than inside somebody's test run.
 */
class CollectionCopyWeaverTest {

    /** What the hooks were handed, in order: "copying", the source, and after the copy "copied", the source, the copy. */
    public static final List<Object> HEARD = new CopyOnWriteArrayList<>();

    /** Stands in for the library's hooks. */
    public static class Recorder {

        /** @param source what is about to be copied */
        public static void copying(Object source) {
            HEARD.addAll(java.util.Arrays.asList("copying", source == null ? "null" : source));
        }

        /**
         * @param source what was copied
         * @param copy   what was made of it
         */
        public static void copied(Object source, Object copy) {
            HEARD.addAll(List.of("copied", source, copy));
        }

        /**
         * @param original the constructor or method a reference names
         * @param source   what it is given
         * @return what it made
         * @throws Throwable what it threw
         */
        public static Object copy(MethodHandle original, Object source) throws Throwable {
            copying(source);
            Object copy = original.invoke(source);
            copied(source, copy);
            return copy;
        }
    }

    /** A library from before #2374. */
    public static class NoHooks {
    }

    @BeforeEach
    void clear() {
        HEARD.clear();
    }

    private static Class<?> woven() {
        return new ByteBuddy()
                .redefine(CollectionCopySample.class)
                .visit(CollectionCopyWeaver.of(Recorder.class))
                .make()
                .load(CollectionCopyWeaverTest.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
    }

    private static Object call(String method, Class<?> type, Object source) throws ReflectiveOperationException {
        HEARD.clear();
        return woven().getMethod(method, type).invoke(null, source);
    }

    @Test
    @DisplayName("a constructor or a copyOf is handed over with its source, and returns what it returned before")
    void aCopyIsHandedOver() throws ReflectiveOperationException {
        Collection<Object> source = new HashSet<>(List.of("one"));
        for (String method : List.of("plain", "copyOf")) {
            Object copy = call(method, Collection.class, source);
            assertEquals(List.of("one"), copy, method);
            assertEquals(List.of("copying", source, "copied", source, copy), HEARD, method);
            assertSame(copy, HEARD.get(4), method + " hands over the copy the program gets");
        }
        Object map = call("map", Map.class, Map.of("k", "v"));
        assertEquals(List.of("copying", Map.of("k", "v"), "copied", Map.of("k", "v"), map), HEARD);
        Object sorted = call("sorted", SortedSet.class, new TreeSet<>(List.of("one")));
        assertSame(sorted, HEARD.get(4));
        Object queue = call("ofAClass", PriorityQueue.class, new PriorityQueue<>(List.of("one")));
        assertSame(queue, HEARD.get(4));
    }

    @Test
    @DisplayName("so it is when nothing uses it, when another is made in its arguments, and after a branch there")
    void everyShapeVerifies() throws ReflectiveOperationException {
        List<String> source = List.of("one");
        call("dropped", Collection.class, source);
        assertEquals(List.of("copying", source, "copied", source, source, "copying", source, "copied", source, source), HEARD);

        call("nested", Collection.class, source);
        assertEquals(List.of("copying", source, "copied", source, new HashSet<>(source),
                "copying", new HashSet<>(source), "copied", new HashSet<>(source), source), HEARD, "the inner one first");

        HEARD.clear();
        woven().getMethod("withABranchInItsArguments", Collection.class, boolean.class).invoke(null, source, false);
        assertEquals(List.of("copying", source, "copied", source, source), HEARD);

        HEARD.clear();
        assertEquals("3.5[one]1", woven().getMethod("amongTwoSlotValues", Collection.class, long.class, double.class)
                .invoke(null, source, 1L, 2.5));
        assertEquals(List.of("copying", source, "copied", source, source), HEARD);
    }

    @Test
    @DisplayName("a reference to a copying constructor or a copyOf is handed over each time it is called (#2376)")
    void aReferenceIsHandedOver() throws ReflectiveOperationException {
        List<Object> source = List.of("one");
        for (String method : List.of("byReference", "byCopyOfReference", "byAKeptReference")) {
            Object copy = call(method, Collection.class, source);
            assertEquals(List.of("copying", source, "copied", source, copy), HEARD, method);
            assertSame(copy, HEARD.get(4), method + " hands over the copy the program gets");
        }
        call("byReferenceForNothing", Collection.class, source);
        assertEquals(List.of("copying", source, "copied", source, source), HEARD);
        assertEquals(List.of(), call("byReferenceWithACapacity", int.class, 1));
        assertEquals(List.of(), HEARD, "no source");
    }

    @Test
    @DisplayName("a super(source) is a read of the source, and nothing is handed over after it")
    void aSuperCallIsARead() throws ReflectiveOperationException {
        List<String> source = List.of("one");
        assertEquals(source, woven().getConstructor(Collection.class).newInstance(source));
        assertEquals(List.of("copying", source), HEARD);

        HEARD.clear();
        woven().getConstructor(Object[].class).newInstance((Object) new Object[] {"one"});
        assertEquals(List.of("copying", source, "copied", source, source, "copying", source), HEARD,
                "the copy made for this(...), then the super(...) of the constructor it goes to");
    }

    @Test
    @DisplayName("a constructor that takes no source, and a static initializer, are left alone")
    void othersAreLeftAlone() throws ReflectiveOperationException {
        woven().getMethod("withACapacity").invoke(null);
        assertEquals(List.of(), HEARD);
    }

    @Test
    @DisplayName("a copy of null throws what it threw, where it threw it")
    void aNullSourceStillThrows() throws ReflectiveOperationException {
        Object otherwise = new Object();
        assertSame(otherwise, woven().getMethod("orElse", Collection.class, Object.class).invoke(null, null, otherwise));
        assertEquals(List.of("copying", "null"), HEARD);
    }

    /**
     * ecj leaves the {@code DUP} out when nothing uses the new object, so in {@code new ArrayList<>(kept = source);} the
     * one {@code DUP} after the {@code NEW} is of the source.
     */
    @Test
    @DisplayName("a new object that is never duplicated, with a DUP in its arguments, still verifies")
    void aDupInTheArgumentsIsNotTheNewObjects() throws ReflectiveOperationException {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        String name = "com.example.agentfixture.CompiledByEcj";
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "copy",
                "(Ljava/util/Collection;)Ljava/util/Collection;", null, null);
        method.visitCode();
        method.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.DUP);
        method.visitVarInsn(Opcodes.ASTORE, 1);
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "(Ljava/util/Collection;)V", false);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        ClassFileLocator locator = ClassFileLocator.Simple.of(name, writer.toByteArray());
        TypeDescription type = TypePool.Default.of(new ClassFileLocator.Compound(locator,
                ClassFileLocator.ForClassLoader.ofSystemLoader())).describe(name).resolve();
        Class<?> loaded = new ByteBuddy()
                .redefine(type, locator)
                .visit(CollectionCopyWeaver.of(Recorder.class))
                .make()
                .load(CollectionCopyWeaverTest.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();

        List<String> source = List.of("one");
        assertSame(source, loaded.getMethod("copy", Collection.class).invoke(null, source));
        assertEquals(List.of("copying", source), HEARD, "nothing holds the copy, so there is nothing to hand over");
    }

    @Test
    @DisplayName("Kotlin's copies are matched by name, owner and what they take (#2375)")
    void kotlinsCopiesAreMatchedByName() {
        String lists = "kotlin/collections/CollectionsKt";
        assertTrue(copies(lists, "toList", "(Ljava/lang/Iterable;)Ljava/util/List;"));
        assertTrue(copies(lists, "toMutableList", "(Ljava/util/Collection;)Ljava/util/List;"));
        assertTrue(copies("kotlin/collections/MapsKt", "toMap", "(Ljava/util/Map;)Ljava/util/Map;"));
        assertFalse(copies(lists, "toMutableList", "([Ljava/lang/Object;)Ljava/util/List;"), "an array");
        assertFalse(copies(lists, "toList", "(Ljava/lang/Iterable;I)Ljava/util/List;"), "two arguments");
        assertFalse(copies(lists, "first", "(Ljava/lang/Iterable;)Ljava/lang/Object;"), "no copy");
        assertFalse(copies("com/example/CollectionsKt", "toList", "(Ljava/lang/Iterable;)Ljava/util/List;"));
        assertFalse(CollectionCopyWeaver.copies(Opcodes.INVOKEVIRTUAL, lists, "toList", "(Ljava/lang/Iterable;)Ljava/util/List;"));
    }

    private static boolean copies(String owner, String name, String descriptor) {
        return CollectionCopyWeaver.copies(Opcodes.INVOKESTATIC, owner, name, descriptor);
    }

    @Test
    @DisplayName("a library without the hooks is refused when the agent installs")
    void versionSkewIsRefused() {
        assertThrows(IllegalStateException.class, () -> CollectionCopyWeaver.of(NoHooks.class));
    }
}
