package se.deversity.asynctest.agent;

import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call {@link NativeCallWeaver} turned into an {@code invokedynamic} runs through the library's
 * bootstrap and is timed on the virtual thread that makes it (#2195). A JNI method blocking in the
 * kernel cannot be had without a native library, so the woven call's target is a plain static
 * method that sleeps, and the weaver is told it is native: the bootstrap links whatever the
 * constant method handle names, so what is checked is the whole path from the rewritten call site
 * to the finding.
 */
@Tag("e2e")
class NativeCallTimingTest {

    private static final String NAME = "se/deversity/asynctest/agent/GeneratedNativeCalls";

    private static AsyncFindings findings;
    private static MethodHandle call;

    /** {@code static int blocking(int millis)} sleeps; {@code static int call(int)} calls it. */
    private static byte[] calls() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, NAME, null, "java/lang/Object", null);
        MethodVisitor blocking = cw.visitMethod(Opcodes.ACC_STATIC, "blocking", "(I)I", null,
                new String[] {"java/lang/InterruptedException"});
        blocking.visitCode();
        blocking.visitVarInsn(Opcodes.ILOAD, 0);
        blocking.visitInsn(Opcodes.I2L);
        blocking.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V", false);
        blocking.visitVarInsn(Opcodes.ILOAD, 0);
        blocking.visitInsn(Opcodes.IRETURN);
        blocking.visitMaxs(0, 0);
        blocking.visitEnd();
        MethodVisitor caller = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "call", "(I)I", null,
                new String[] {"java/lang/InterruptedException"});
        caller.visitCode();
        caller.visitVarInsn(Opcodes.ILOAD, 0);
        caller.visitMethodInsn(Opcodes.INVOKESTATIC, NAME, "blocking", "(I)I", false);
        caller.visitInsn(Opcodes.IRETURN);
        caller.visitMaxs(0, 0);
        caller.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @BeforeAll
    static void defineTheWovenCalls() throws ReflectiveOperationException {
        byte[] bytes = calls();
        TypePool pool = TypePool.Default.of(ClassFileLocator.Simple.of(NAME.replace('/', '.'), bytes));
        NativeCallWeaver.NativeLookup sayNative = new NativeCallWeaver.NativeLookup(
                NAME, pool.describe(NAME.replace('/', '.')).resolve(), pool) {
            @Override
            boolean isNative(String owner, String name, String descriptor) {
                return NAME.equals(owner) && "blocking".equals(name);
            }
        };
        Class<?> woven = MethodHandles.lookup().defineClass(NativeCallWeaverTest.weave(bytes, sayNative));
        call = MethodHandles.lookup().findStatic(woven, "call", MethodType.methodType(int.class, int.class));
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 3, useVirtualThreads = true,
            includes = DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD)
    void blockInTheWovenNativeCall() throws Throwable {
        int slept = (int) call.invokeExact(20);
        assertTrue(slept == 20);
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violations().stream()
                            .anyMatch(v -> v.toString().contains("Long native hold in GeneratedNativeCalls.blocking")),
                    "every round's two virtual threads spent 20 ms in the woven call, and no long native hold "
                            + "named it, so the invokedynamic did not reach the bootstrap or the wrapper did not "
                            + "time the call. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
