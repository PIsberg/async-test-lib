package se.deversity.asynctest.agent;

import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link NativeCallWeaver} rewrites (#2195): a call to a native method becomes an
 * {@code invokedynamic} bootstrapped by the library, a {@code Linker.downcallHandle} is followed by
 * the hook that wraps its handle, and everything else is left as it was.
 */
class NativeCallWeaverTest {

    static final String HOOKS = "se/deversity/asynctest/AgentNativeHooks";
    private static final String NAME = "com/example/generated/NativeBindings";

    /** A class with {@code static native int blocking(int)}, a caller of it, and a caller of {@code System.nanoTime}. */
    static byte[] bindings(int version) {
        return bindings(version, NAME);
    }

    /** {@return the same class, named {@code name}} */
    static byte[] bindings(int version, String name) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(version, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "blocking", "(I)I", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_NATIVE, "own", "(J)V", null, null).visitEnd();
        MethodVisitor call = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "call", "(I)I", null, null);
        call.visitCode();
        call.visitVarInsn(Opcodes.ILOAD, 0);
        call.visitMethodInsn(Opcodes.INVOKESTATIC, name, "blocking", "(I)I", false);
        call.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
        call.visitInsn(Opcodes.POP2);
        call.visitInsn(Opcodes.IRETURN);
        call.visitMaxs(0, 0);
        call.visitEnd();
        MethodVisitor inst = cw.visitMethod(Opcodes.ACC_PUBLIC, "callOwn", "()V", null, null);
        inst.visitCode();
        inst.visitVarInsn(Opcodes.ALOAD, 0);
        inst.visitInsn(Opcodes.LCONST_1);
        inst.visitMethodInsn(Opcodes.INVOKESPECIAL, name, "own", "(J)V", false);
        inst.visitInsn(Opcodes.RETURN);
        inst.visitMaxs(0, 0);
        inst.visitEnd();
        MethodVisitor link = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "link",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        link.visitCode();
        link.visitVarInsn(Opcodes.ALOAD, 0);
        link.visitTypeInsn(Opcodes.CHECKCAST, NativeCallWeaver.LINKER);
        link.visitVarInsn(Opcodes.ALOAD, 1);
        link.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/foreign/MemorySegment");
        link.visitVarInsn(Opcodes.ALOAD, 2);
        link.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/foreign/FunctionDescriptor");
        link.visitInsn(Opcodes.ICONST_0);
        link.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/foreign/Linker$Option");
        link.visitMethodInsn(Opcodes.INVOKEINTERFACE, NativeCallWeaver.LINKER, "downcallHandle",
                NativeCallWeaver.DOWNCALL_AT, true);
        link.visitInsn(Opcodes.ARETURN);
        link.visitMaxs(0, 0);
        link.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** {@return {@code bytes} woven, with native calls decided by {@code lookup} or by the class's own declarations} */
    static byte[] weave(byte[] bytes, NativeCallWeaver.NativeLookup lookup) {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        boolean indy = (reader.readShort(6) & 0xFFFF) >= Opcodes.V1_7;
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new NativeCallWeaver.NativeCallVisitor(
                        super.visitMethod(access, name, descriptor, signature, exceptions), HOOKS,
                        "com.example.generated.NativeBindings." + name, indy ? lookup : null);
            }
        }, 0);
        return writer.toByteArray();
    }

    static NativeCallWeaver.NativeLookup lookupOf(byte[] bytes) {
        TypePool pool = TypePool.Default.of(ClassFileLocator.Simple.of(NAME.replace('/', '.'), bytes));
        return new NativeCallWeaver.NativeLookup(NAME, pool.describe(NAME.replace('/', '.')).resolve(), pool);
    }

    /** Every call instruction in {@code method}, as "opcode owner.name descriptor" or "indy name descriptor bootstrap target label". */
    static List<String> calls(byte[] bytes, String method) {
        List<String> seen = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!method.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String n, String d, boolean itf) {
                        seen.add(opcode + " " + owner + "." + n + d);
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        seen.add("ldc " + value);
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String n, String d, Handle bootstrap, Object... args) {
                        Handle target = (Handle) args[0];
                        seen.add("indy " + n + d + " " + bootstrap.getOwner() + "." + bootstrap.getName()
                                + " " + target.getTag() + ":" + target.getOwner() + "." + target.getName()
                                + target.getDesc() + " " + args[1]);
                    }
                };
            }
        }, 0);
        return seen;
    }

    @Test
    void aStaticNativeCallBecomesABootstrappedInvokedynamicAndNanoTimeDoesNot() {
        byte[] bytes = bindings(Opcodes.V21);
        byte[] woven = weave(bytes, lookupOf(bytes));

        assertEquals(List.of(
                "indy blocking(I)I " + HOOKS + ".nativeCall " + Opcodes.H_INVOKESTATIC + ":" + NAME
                        + ".blocking(I)I NativeBindings.blocking",
                Opcodes.INVOKESTATIC + " java/lang/System.nanoTime()J"), calls(woven, "call"));
    }

    @Test
    void aPrivateNativeCallTakesItsReceiverFirst() {
        byte[] bytes = bindings(Opcodes.V21);

        assertEquals(List.of("indy own(L" + NAME + ";J)V " + HOOKS + ".nativeCall " + Opcodes.H_INVOKESPECIAL + ":"
                + NAME + ".own(J)V NativeBindings.own"), calls(weave(bytes, lookupOf(bytes)), "callOwn"));
    }

    @Test
    void aDowncallHandleIsHandedToTheHookAsItIsMade() {
        byte[] bytes = bindings(Opcodes.V21);

        assertEquals(List.of(
                Opcodes.INVOKEINTERFACE + " " + NativeCallWeaver.LINKER + ".downcallHandle" + NativeCallWeaver.DOWNCALL_AT,
                "ldc com.example.generated.NativeBindings.link",
                Opcodes.INVOKESTATIC + " " + HOOKS + ".downcall" + NativeCallWeaver.DOWNCALL_HOOK_DESCRIPTOR),
                calls(weave(bytes, lookupOf(bytes)), "link"));
    }

    @Test
    void aClassFileTooOldForInvokedynamicKeepsItsNativeCalls() {
        byte[] bytes = bindings(Opcodes.V1_6);

        assertEquals(List.of(Opcodes.INVOKESTATIC + " " + NAME + ".blocking(I)I",
                Opcodes.INVOKESTATIC + " java/lang/System.nanoTime()J"), calls(weave(bytes, lookupOf(bytes)), "call"));
    }

    @Test
    void theJdksOwnNativesAreLeftAloneButJnasAreNot() {
        assertTrue(NativeCallWeaver.jdkOwn("java/lang/System"));
        assertTrue(NativeCallWeaver.jdkOwn("jdk/internal/misc/Unsafe"));
        assertTrue(NativeCallWeaver.jdkOwn("sun/nio/ch/IOUtil"));
        assertTrue(NativeCallWeaver.jdkOwn("com/sun/management/internal/Flag"));
        assertFalse(NativeCallWeaver.jdkOwn("com/sun/jna/Native"));
        assertFalse(NativeCallWeaver.jdkOwn("org/rocksdb/RocksDB"));
    }

    @Test
    void onlyLinkersDowncallHandleIsMatched() {
        assertTrue(NativeCallWeaver.makesDowncall(Opcodes.INVOKEINTERFACE, NativeCallWeaver.LINKER, "downcallHandle",
                NativeCallWeaver.DOWNCALL_ANY));
        assertFalse(NativeCallWeaver.makesDowncall(Opcodes.INVOKEINTERFACE, NativeCallWeaver.LINKER, "upcallStub",
                NativeCallWeaver.DOWNCALL_ANY));
        assertFalse(NativeCallWeaver.makesDowncall(Opcodes.INVOKEVIRTUAL, NativeCallWeaver.LINKER, "downcallHandle",
                NativeCallWeaver.DOWNCALL_AT));
    }

    @Test
    void aLibraryWithoutTheHooksIsRefused() {
        assertThrows(IllegalStateException.class, () -> NativeCallWeaver.of(Object.class));
    }
}
