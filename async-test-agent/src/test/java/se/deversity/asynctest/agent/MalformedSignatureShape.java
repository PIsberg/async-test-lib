package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * A class whose generic signature passes a type argument to a superclass that declares no type
 * parameter, the shape a shading or minimizing tool leaves behind (#1985). Armeria's shaded Guava
 * has it: {@code MapMakerInternalMap$WeakKeyStrongValueEntry} names a parameterized superclass that
 * no longer matches its declaration. The JVM never reads the signature, so the class loads and runs;
 * Byte Buddy resolving the hierarchy's generic types threw
 * {@code MalformedParameterizedTypeException} and the class was left unwoven, with a line on stderr
 * on every JVM start.
 */
final class MalformedSignatureShape {

    static final String NAME = ValueClassShape.PACKAGE + ".MalformedEntry";
    private static final String BASE = ValueClassShape.PACKAGE + ".MalformedBase";

    private MalformedSignatureShape() {
    }

    /**
     * Defines both classes in a loader of its own while the agent is installed, runs the subclass,
     * and returns what the agent printed meanwhile.
     */
    static String loadAndCaptureAgentOutput() throws Exception {
        Map<String, byte[]> classes = Map.of(BASE, base(), NAME, entry());
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            ClassLoader loader = new ClassLoader(MalformedSignatureShape.class.getClassLoader()) {
                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    byte[] bytes = classes.get(name);
                    if (bytes == null) {
                        throw new ClassNotFoundException(name);
                    }
                    return defineClass(name, bytes, 0, bytes.length);
                }

                // Byte Buddy reads the superclass's bytes through the loader to describe it.
                @Override
                public InputStream getResourceAsStream(String name) {
                    for (Map.Entry<String, byte[]> e : classes.entrySet()) {
                        if (name.equals(e.getKey().replace('.', '/') + ".class")) {
                            return new ByteArrayInputStream(e.getValue());
                        }
                    }
                    return super.getResourceAsStream(name);
                }
            };
            Class<?> type = loader.loadClass(NAME);
            // Runs the subclass, so a class that failed verification would throw here.
            Object entry = type.getConstructor().newInstance();
            type.getMethod("read").invoke(entry);
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private static byte[] base() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, BASE.replace('.', '/'), null, "java/lang/Object", null);
        constructor(cw, "java/lang/Object");
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] entry() {
        String internal = NAME.replace('.', '/');
        String base = BASE.replace('.', '/');
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        // MalformedBase declares no type parameter, yet the signature passes it one.
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internal,
                "L" + base + "<Ljava/lang/String;>;", base, null);
        cw.visitField(Opcodes.ACC_PRIVATE, "value", "Ljava/lang/Object;", null, null).visitEnd();
        constructor(cw, base);
        MethodVisitor read = cw.visitMethod(Opcodes.ACC_PUBLIC, "read", "()Ljava/lang/Object;", null, null);
        read.visitCode();
        read.visitVarInsn(Opcodes.ALOAD, 0);
        read.visitFieldInsn(Opcodes.GETFIELD, internal, "value", "Ljava/lang/Object;");
        read.visitInsn(Opcodes.ARETURN);
        read.visitMaxs(0, 0);
        read.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void constructor(ClassWriter cw, String superName) {
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }
}
