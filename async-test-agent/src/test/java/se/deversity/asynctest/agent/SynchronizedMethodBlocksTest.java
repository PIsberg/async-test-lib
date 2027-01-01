package se.deversity.asynctest.agent;

import com.example.agentfixture.SynchronizedMethodShapes;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link SynchronizedMethodBlocks} makes of a {@code synchronized} method does what the method did (#2113). The
 * rewritten class is defined by a loader of its own, so the JVM verifies it, its frames included.
 */
class SynchronizedMethodBlocksTest {

    private static final class Defining extends ClassLoader {
        Defining() {
            super(SynchronizedMethodBlocksTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] classFile) {
            Class<?> type = defineClass(name, classFile, 0, classFile.length);
            resolveClass(type);
            return type;
        }
    }

    private static byte[] classFileOf(Class<?> type) throws IOException {
        try (InputStream in = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            return in.readAllBytes();
        }
    }

    private static Class<?> rewrittenShapes() throws IOException {
        byte[] blocks = SynchronizedMethodBlocks.rewrite(classFileOf(SynchronizedMethodShapes.class)).orElseThrow();
        return new Defining().define(SynchronizedMethodShapes.class.getName(), blocks);
    }

    private static Object call(Object target, String name, Object... arguments) throws Exception {
        Method method = Stream.of(target.getClass().getMethods()).filter(m -> m.getName().equals(name)).findFirst()
                .orElseThrow();
        return method.invoke(target, arguments);
    }

    @Test
    @DisplayName("every shape of body returns what it did, with the monitor held inside and let go after")
    void everyShapeDoesWhatItDid() throws Exception {
        Class<?> shapes = rewrittenShapes();
        assertTrue(Stream.of(shapes.getDeclaredMethods()).noneMatch(m -> Modifier.isSynchronized(m.getModifiers())),
                "a flag left over would take the monitor ahead of the block");
        Object target = shapes.getConstructor().newInstance();

        assertEquals(7L, call(target, "add", 3L, 4.5));
        assertEquals(3, call(target, "branches", 10));
        assertEquals(2, call(target, "branches", 2));
        assertEquals(-2, call(target, "branches", -1));
        assertEquals("caughttrue;finallytrue", call(target, "handles", (Object) null));
        assertEquals("x;finallytrue", call(target, "handles", "x"));
        assertEquals(10, call(target, "recursive", 4));
        assertEquals(true, call(target, "nested"));
        assertEquals(true, call(target, "onClass"));
        assertFalse(Thread.holdsLock(target), "each return lets the monitor go, as often as it was taken");
        assertFalse(Thread.holdsLock(shapes), "and so does a static one");
    }

    @Test
    @DisplayName("an exception leaves with its own message, and the monitor behind it")
    void anExceptionLetsTheMonitorGo() throws Exception {
        Class<?> shapes = rewrittenShapes();
        Object target = shapes.getConstructor().newInstance();

        for (String failing : List.of("fails", "classFails")) {
            InvocationTargetException thrown = assertThrows(InvocationTargetException.class, () -> call(target, failing));
            assertEquals("held true", thrown.getCause().getMessage());
            assertEquals(failing, thrown.getCause().getStackTrace()[0].getMethodName());
        }
        assertFalse(Thread.holdsLock(target));
        assertFalse(Thread.holdsLock(shapes));
    }

    @Test
    @DisplayName("the entry has the line the body starts at, so a report can name it")
    void theEntryHasALine() throws Exception {
        byte[] blocks = SynchronizedMethodBlocks.rewrite(classFileOf(SynchronizedMethodShapes.class)).orElseThrow();
        List<String> withoutLine = new ArrayList<>();
        new ClassReader(blocks).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean line;

                    @Override
                    public void visitLineNumber(int number, Label start) {
                        line = true;
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.MONITORENTER && !line) {
                            withoutLine.add(name);
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of(), withoutLine);
    }

    @Test
    @DisplayName("a class with no synchronized method is handed on untouched")
    void nothingToDo() throws Exception {
        assertTrue(SynchronizedMethodBlocks.rewrite(classFileOf(SynchronizedMethodBlocksTest.class)).isEmpty());
    }

    /**
     * {@code synchronized int m(int)} that stores an integer over {@code this}, or that has a frame which no longer has
     * {@code this} in local 0, as an optimizer writes once the method does not read it again.
     */
    private static byte[] withoutThis(boolean store) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "com/example/agentfixture/WithoutThis", null,
                "java/lang/Object", null);
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        MethodVisitor m = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNCHRONIZED, "m", "(I)I", null, null);
        m.visitCode();
        if (store) {
            m.visitVarInsn(Opcodes.ILOAD, 1);
            m.visitVarInsn(Opcodes.ISTORE, 0);
        }
        Label positive = new Label();
        m.visitVarInsn(Opcodes.ILOAD, 1);
        m.visitJumpInsn(Opcodes.IFGT, positive);
        m.visitInsn(Opcodes.ICONST_0);
        m.visitInsn(Opcodes.IRETURN);
        m.visitLabel(positive);
        m.visitFrame(Opcodes.F_FULL, 2, new Object[] {store ? Opcodes.INTEGER : Opcodes.TOP, Opcodes.INTEGER}, 0,
                new Object[0]);
        m.visitVarInsn(Opcodes.ILOAD, 1);
        m.visitInsn(Opcodes.IRETURN);
        m.visitMaxs(1, 2);
        m.visitEnd();
        MethodVisitor other = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNCHRONIZED, "other", "()Z", null, null);
        other.visitCode();
        other.visitVarInsn(Opcodes.ALOAD, 0);
        other.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", false);
        other.visitInsn(Opcodes.IRETURN);
        other.visitMaxs(1, 1);
        other.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    @DisplayName("a method whose local 0 stops being this keeps its flag, and the others of the class lose theirs")
    void aMethodThatLosesThisIsLeftAlone() throws Exception {
        for (boolean store : new boolean[] {true, false}) {
            Class<?> type = new Defining().define("com.example.agentfixture.WithoutThis",
                    SynchronizedMethodBlocks.rewrite(withoutThis(store)).orElseThrow());
            Object target = type.getConstructor().newInstance();
            assertTrue(Modifier.isSynchronized(type.getMethod("m", int.class).getModifiers()), "store " + store);
            assertEquals(5, call(target, "m", 5));
            assertFalse(Modifier.isSynchronized(type.getMethod("other").getModifiers()), "store " + store);
            assertEquals(true, call(target, "other"));
        }
    }

    @Test
    @DisplayName("a class the JVM asks about again gets what it was loaded with: blocks, or its flags")
    void aLoadedClassKeepsItsShape() throws Exception {
        SynchronizedMethodBlocks transformer = new SynchronizedMethodBlocks((loader, name, modifiers) -> true);
        byte[] classFile = classFileOf(SynchronizedMethodShapes.class);
        String name = "com/example/agentfixture/SynchronizedMethodShapes";
        ClassLoader loader = new Defining();
        assertNull(transformer.transform(loader, name, SynchronizedMethodShapes.class, null, classFile),
                "loaded before the agent: the JVM refuses to change a modifier now");

        byte[] atLoad = transformer.transform(loader, name, null, null, classFile);
        assertNotNull(atLoad);
        assertArrayEquals(atLoad, transformer.transform(loader, name, SynchronizedMethodShapes.class, null, classFile),
                "loaded as blocks: the flags of its class file no longer match it");
        assertNull(transformer.transform(new Defining(), name, SynchronizedMethodShapes.class, null, classFile),
                "another loader's class of that name");
    }

    @Test
    @DisplayName("a class the agent does not weave, and the JDK's own, are not looked at")
    void onlyWovenClasses() throws Exception {
        SynchronizedMethodBlocks transformer = new SynchronizedMethodBlocks((loader, name, modifiers) -> false);
        byte[] classFile = classFileOf(SynchronizedMethodShapes.class);
        assertNull(transformer.transform(new Defining(), "a/B", null, null, classFile));
        assertNull(new SynchronizedMethodBlocks((loader, name, modifiers) -> true)
                .transform(null, "java/util/Vector", null, null, classFile));
    }

    @Test
    @DisplayName("a class that cannot be read stays as it is, and the reason is said")
    void anUnreadableClassIsLeftAlone() {
        PrintStream stderr = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            assertNull(new SynchronizedMethodBlocks((loader, name, modifiers) -> true)
                    .transform(new Defining(), "a/B", null, null, new byte[] {1, 2, 3}));
        } finally {
            System.setErr(stderr);
        }
        assertTrue(said.toString(StandardCharsets.UTF_8).contains("Left the synchronized methods of a.B as they are"),
                said.toString(StandardCharsets.UTF_8));
    }
}
