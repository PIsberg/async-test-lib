package se.deversity.asynctest.agent;

import com.example.agentfixture.CloseCallShapes;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which {@code close()} calls {@code LockOwnerCloseWeaver} hands to the library, read off the woven
 * bytes, and that a woven call still runs with the receiver it was given (#1986).
 */
class LockOwnerCloseWeaverTest {

    /** Stands in for the library's hook, recording what it was handed. */
    public static final class StubHooks {
        static final List<Object> CLOSING = new ArrayList<>();

        public static void lockOwnerClosing(Object owner) {
            CLOSING.add(owner);
        }
    }

    private static byte[] bytesOf(Class<?> type) throws IOException {
        try (InputStream in = type.getClassLoader()
                .getResourceAsStream(type.getName().replace('.', '/') + ".class")) {
            assertNotNull(in, "fixture class must be on the test class path");
            return in.readAllBytes();
        }
    }

    private static byte[] woven(Class<?> type) throws IOException {
        ClassReader reader = new ClassReader(bytesOf(type));
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(LockOwnerCloseWeaver.of(StubHooks.class)
                .wrap(null, writer, null, null, null, null, 0, 0), 0);
        return writer.toByteArray();
    }

    /** {@return the number of hook calls in each method of {@code classFile}} */
    private static Map<String, Integer> hooksPerMethod(byte[] classFile) {
        Map<String, Integer> hooks = new HashMap<>();
        new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                hooks.put(name, 0);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called,
                                                String calledDescriptor, boolean isInterface) {
                        if (LockOwnerCloseWeaver.HOOK.equals(called)) {
                            hooks.merge(name, 1, Integer::sum);
                        }
                    }
                };
            }
        }, 0);
        return hooks;
    }

    @Test
    void aCloseOutsideTheJdkOrThroughTheCloseableInterfacesIsHanded() throws IOException {
        Map<String, Integer> hooks = hooksPerMethod(woven(CloseCallShapes.class));
        assertEquals(1, hooks.get("closeAnAutoCloseable"), hooks.toString());
        assertEquals(1, hooks.get("closeACloseable"), hooks.toString());
        assertEquals(1, hooks.get("closeAContext"), hooks.toString());
        assertEquals(0, hooks.get("closeAReader"), "a JDK class's own close releases no user lock: " + hooks);
    }

    @Test
    void aSuperCloseIsNotASecondClose() throws IOException {
        assertEquals(0, hooksPerMethod(woven(CloseCallShapes.Sub.class)).get("close"),
                "super.close() is the same close the caller's woven call already reported");
    }

    @Test
    void theWovenCallStillClosesTheReceiverItWasGiven() throws Exception {
        byte[] bytes = woven(CloseCallShapes.class);
        ClassLoader loader = new ClassLoader(LockOwnerCloseWeaverTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(CloseCallShapes.class.getName())) {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> done = findLoadedClass(name);
                        return done != null ? done : defineClass(name, bytes, 0, bytes.length);
                    }
                }
                return super.loadClass(name, resolve);
            }
        };
        Class<?> wovenType = loader.loadClass(CloseCallShapes.class.getName());
        boolean[] closed = {false};
        AutoCloseable receiver = () -> closed[0] = true;
        StubHooks.CLOSING.clear();

        wovenType.getMethod("closeAnAutoCloseable", AutoCloseable.class).invoke(null, receiver);

        assertTrue(closed[0], "the original close() must still run");
        assertEquals(1, StubHooks.CLOSING.size());
        assertSame(receiver, StubHooks.CLOSING.get(0), "the hook gets the receiver, copied off the stack");
    }

    @Test
    void onlyAJdkOwnerOtherThanTheCloseableInterfacesIsLeftAlone() {
        assertTrue(LockOwnerCloseWeaver.mayOwnALock("java/lang/AutoCloseable"));
        assertTrue(LockOwnerCloseWeaver.mayOwnALock("java/io/Closeable"));
        assertTrue(LockOwnerCloseWeaver.mayOwnALock("net/openhft/chronicle/map/ExternalMapQueryContext"));
        for (String jdk : List.of("java/io/StringReader", "java/util/concurrent/ExecutorService",
                "javax/sql/PooledConnection", "jdk/internal/Foo", "sun/nio/ch/FileChannelImpl",
                "com/sun/net/httpserver/HttpExchange")) {
            assertFalse(LockOwnerCloseWeaver.mayOwnALock(jdk), jdk);
        }
    }
}
