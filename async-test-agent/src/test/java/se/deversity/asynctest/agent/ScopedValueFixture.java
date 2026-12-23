package se.deversity.asynctest.agent;

import com.example.agentfixture.ScopedTenantAudit;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * The {@code ScopedValue} calls the #2187 e2e tests need, in a class generated at run time: the
 * test sources compile for Java 21, where {@code ScopedValue} is a preview API they cannot name.
 * The class is defined in the fixture package after the agent attached, so its call sites are woven
 * like any compiled fixture's.
 */
final class ScopedValueFixture {

    private static final String NAME = "com/example/agentfixture/GeneratedScopedTenant";
    private static final String SV = "java/lang/ScopedValue";
    private static final String OBJECT = "Ljava/lang/Object;";

    /** {@code Object bind(Object value, Object bound)}: {@code ScopedValue.where(value, bound)}. */
    final MethodHandle bind;
    /** {@code Object read(Object value)}: {@code value.orElse("default")}. */
    final MethodHandle read;
    /** A new {@code ScopedValue}. */
    final Object tenant;

    private ScopedValueFixture(MethodHandle bind, MethodHandle read, Object tenant) {
        this.bind = bind;
        this.read = read;
        this.tenant = tenant;
    }

    /** {@return the fixture, or {@code null} below JDK 25, where ScopedValue is not final API} */
    static ScopedValueFixture define() throws ReflectiveOperationException {
        if (Runtime.version().feature() < 25) {
            return null;
        }
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, NAME, null, "java/lang/Object", null);
        MethodVisitor bindMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "bind",
                "(" + OBJECT + OBJECT + ")" + OBJECT, null, null);
        bindMv.visitCode();
        bindMv.visitVarInsn(Opcodes.ALOAD, 0);
        bindMv.visitTypeInsn(Opcodes.CHECKCAST, SV);
        bindMv.visitVarInsn(Opcodes.ALOAD, 1);
        bindMv.visitMethodInsn(Opcodes.INVOKESTATIC, SV, "where",
                "(L" + SV + ";" + OBJECT + ")L" + SV + "$Carrier;", false);
        bindMv.visitInsn(Opcodes.ARETURN);
        bindMv.visitMaxs(0, 0);
        bindMv.visitEnd();
        MethodVisitor readMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "read",
                "(" + OBJECT + ")" + OBJECT, null, null);
        readMv.visitCode();
        readMv.visitVarInsn(Opcodes.ALOAD, 0);
        readMv.visitTypeInsn(Opcodes.CHECKCAST, SV);
        readMv.visitLdcInsn("default");
        readMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SV, "orElse", "(" + OBJECT + ")" + OBJECT, false);
        readMv.visitInsn(Opcodes.ARETURN);
        readMv.visitMaxs(0, 0);
        readMv.visitEnd();
        cw.visitEnd();
        Class<?> generated = ScopedTenantAudit.lookup().defineClass(cw.toByteArray());
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        MethodType two = MethodType.methodType(Object.class, Object.class, Object.class);
        MethodType one = MethodType.methodType(Object.class, Object.class);
        Object tenant = Class.forName("java.lang.ScopedValue").getMethod("newInstance").invoke(null);
        return new ScopedValueFixture(lookup.findStatic(generated, "bind", two),
                lookup.findStatic(generated, "read", one), tenant);
    }

    /** Runs {@code body} with {@link #tenant} bound to {@code value} through the woven {@code where}. */
    void runBound(Object value, Runnable body) throws Throwable {
        Object carrier = bind.invoke(tenant, value);
        carrier.getClass().getMethod("run", Runnable.class).invoke(carrier, body);
    }

    /** {@return what the woven {@code orElse} reads on the calling thread} */
    Object readTenant() {
        try {
            return read.invoke(tenant);
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }
}
