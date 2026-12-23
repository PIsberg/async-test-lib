package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Which kotlinx calls {@link KotlinChannelWeaver} replaces (#2194), and with what. The shapes are the
 * ones kotlinc 2 emits against kotlinx 1.11, read from the Kotlin fixture's bytecode.
 */
class KotlinChannelWeaverTest {

    private static final String OBJ = "Ljava/lang/Object;";
    private static final String CONT = "Lkotlin/coroutines/Continuation;";
    private static final String CH = "kotlinx/coroutines/channels/";

    @Test
    @DisplayName("emit, send, receive, close and cancel match on every owner kotlinc names; nothing else does")
    void rows() {
        assertEquals("flowEmit", hook(Opcodes.INVOKEINTERFACE, "kotlinx/coroutines/flow/FlowCollector", "emit",
                "(" + OBJ + CONT + ")" + OBJ));
        for (String owner : List.of(CH + "Channel", CH + "SendChannel", CH + "ProducerScope")) {
            assertEquals("channelSend", hook(Opcodes.INVOKEINTERFACE, owner, "send", "(" + OBJ + CONT + ")" + OBJ));
            assertEquals("channelClose", hook(Opcodes.INVOKEINTERFACE, owner, "close", "(Ljava/lang/Throwable;)Z"));
        }
        for (String owner : List.of(CH + "Channel", CH + "ReceiveChannel")) {
            assertEquals("channelReceive", hook(Opcodes.INVOKEINTERFACE, owner, "receive", "(" + CONT + ")" + OBJ));
            assertEquals("channelCancel", hook(Opcodes.INVOKEINTERFACE, owner, "cancel",
                    "(Ljava/util/concurrent/CancellationException;)V"));
        }
        assertEquals("channelCloseDefault", hook(Opcodes.INVOKESTATIC, CH + "SendChannel", "close$default",
                "(L" + CH + "SendChannel;Ljava/lang/Throwable;I" + OBJ + ")Z"));
        assertEquals("channelCancelDefault", hook(Opcodes.INVOKESTATIC, CH + "ReceiveChannel", "cancel$default",
                "(L" + CH + "ReceiveChannel;Ljava/util/concurrent/CancellationException;I" + OBJ + ")V"));
        // MutableSharedFlow allows concurrent emit, and its call site names it, not FlowCollector.
        assertNull(KotlinChannelWeaver.rowFor(Opcodes.INVOKEINTERFACE, "kotlinx/coroutines/flow/MutableSharedFlow",
                "emit", "(" + OBJ + CONT + ")" + OBJ));
        // trySend does not suspend and is not a wait.
        assertNull(KotlinChannelWeaver.rowFor(Opcodes.INVOKEINTERFACE, CH + "Channel", "trySend-JP2dKIU",
                "(" + OBJ + ")" + OBJ));
        // A send on a class of the caller's own is not kotlinx's.
        assertNull(KotlinChannelWeaver.rowFor(Opcodes.INVOKEVIRTUAL, "com/example/Outbox", "send",
                "(" + OBJ + CONT + ")" + OBJ));
    }

    private static String hook(int opcode, String owner, String name, String descriptor) {
        KotlinChannelWeaver.Row row = KotlinChannelWeaver.rowFor(opcode, owner, name, descriptor);
        assertNotNull(row, owner + "." + name + descriptor);
        return row.hook();
    }

    @Test
    @DisplayName("a send becomes one INVOKESTATIC of the hook taking the same stack")
    void replacesTheCall() {
        ClassWriter source = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        source.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/example/Producer", null, "java/lang/Object", null);
        MethodVisitor mv = source.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "produce",
                "(L" + CH + "Channel;" + CONT + ")" + OBJ, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, CH + "Channel", "send", "(" + OBJ + CONT + ")" + OBJ, true);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        source.visitEnd();

        ClassWriter woven = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        new ClassReader(source.toByteArray()).accept(new ClassVisitor(Opcodes.ASM9, woven) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new KotlinChannelWeaver.ChannelVisitor(
                        super.visitMethod(access, name, descriptor, signature, exceptions),
                        "se/deversity/asynctest/AgentCoroutineHooks");
            }
        }, 0);

        List<String> calls = new ArrayList<>();
        new ClassReader(woven.toByteArray()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called, String desc, boolean itf) {
                        calls.add(opcode + " " + owner + "." + called + desc);
                    }
                };
            }
        }, 0);
        assertEquals(List.of(Opcodes.INVOKESTATIC + " se/deversity/asynctest/AgentCoroutineHooks.channelSend("
                + OBJ + OBJ + OBJ + ")" + OBJ), calls);
    }

    @Test
    @DisplayName("a library without the hooks is refused at install")
    void aLibraryWithoutTheHooksIsRefused() {
        assertThrows(IllegalStateException.class, () -> KotlinChannelWeaver.of(Object.class));
    }

    @Test
    @DisplayName("the library's hooks are all there")
    void theLibraryHasEveryHook() throws ClassNotFoundException {
        assertNotNull(KotlinChannelWeaver.of(Class.forName(CoroutineCatchWeaver.HOOKS)));
    }
}
