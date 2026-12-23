package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which handlers {@link CoroutineCatchWeaver} hands to the library (#2192), and that the woven code
 * still verifies and runs. The class is built here in the shape kotlinc and javac give a suspend
 * function, since the agent's tests have no Kotlin on the class path.
 */
class CoroutineCatchWeaverTest {

    private static final String HOOK = "INVOKESTATIC se/deversity/asynctest/AgentCoroutineHooks.coroutineCaught(Ljava/lang/Throwable;Ljava/lang/String;)V";
    private static final String NAME = "se/deversity/asynctest/agent/GeneratedSuspendShapes";
    private static final String SUSPEND = "(Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;";

    @Test
    @DisplayName("a suspend function's handler of a type a cancellation lands in calls the hook first")
    void handlersOfSuspendFunctionsAreWoven() {
        Map<String, List<String>> calls = calls(weave(build()));

        assertEquals(List.of("DUP", "LDC", HOOK, "POP"), calls.get("catchesException"),
                "the handler copies what it caught, hands it over, then runs as written");
        assertEquals(List.of("DUP", "LDC", HOOK, "POP"), calls.get("catchesCancellation"));
        assertEquals(List.of("POP"), calls.get("catchesIoException"),
                "an IOException handler cannot hold a cancellation");
        assertEquals(List.of("ATHROW"), calls.get("hasFinally"), "a finally rethrows, and is left alone");
        assertEquals(List.of("POP"), calls.get("notSuspend"), "a method that is no suspend function is left alone");
    }

    @Test
    @DisplayName("the woven class verifies and its handler still runs")
    void wovenCodeRuns() throws Throwable {
        Class<?> woven = MethodHandles.lookup().defineClass(weave(buildRunnable()));
        Object returned = woven.getMethod("invokeSuspend", Object.class).invoke(null, (Object) null);
        assertEquals("handled", returned, "the cancellation thrown in the body reached the handler past the hook call");
    }

    @Test
    @DisplayName("kotlin's and kotlinx's own classes are left unwoven; finally handlers too")
    void predicates() {
        assertTrue(CoroutineCatchWeaver.kotlinOwn("kotlinx/coroutines/flow/FlowKt"));
        assertTrue(CoroutineCatchWeaver.kotlinOwn("kotlin/coroutines/jvm/internal/BaseContinuationImpl"));
        assertFalse(CoroutineCatchWeaver.kotlinOwn("com/example/Poller"));
        assertTrue(CoroutineCatchWeaver.suspendShaped("invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;"));
        assertTrue(CoroutineCatchWeaver.suspendShaped("poll", SUSPEND));
        assertFalse(CoroutineCatchWeaver.suspendShaped("poll", "(Ljava/lang/Object;)Ljava/lang/Object;"));
        assertFalse(CoroutineCatchWeaver.catching(null));
        assertTrue(CoroutineCatchWeaver.catching("java/lang/Throwable"));
        assertFalse(CoroutineCatchWeaver.catching("java/io/IOException"));
    }

    @Test
    @DisplayName("a library without the hook is refused at install")
    void aLibraryWithoutTheHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> CoroutineCatchWeaver.of(Object.class));
    }

    /** Builds a class with one try-catch per method, each handler storing nothing and returning. */
    private static byte[] build() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                return "java/lang/Object";
            }
        };
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, NAME, null, "java/lang/Object", null);
        method(cw, "catchesException", SUSPEND, "java/lang/Exception");
        method(cw, "catchesCancellation", SUSPEND, "java/util/concurrent/CancellationException");
        method(cw, "catchesIoException", SUSPEND, "java/io/IOException");
        method(cw, "hasFinally", SUSPEND, null);
        method(cw, "notSuspend", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", "java/lang/Exception");
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void method(ClassWriter cw, String name, String descriptor, String type) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, descriptor, null, null);
        mv.visitCode();
        Label start = new Label();
        Label end = new Label();
        Label handler = new Label();
        mv.visitTryCatchBlock(start, end, handler, type);
        mv.visitLabel(start);
        mv.visitLdcInsn("body");
        mv.visitLabel(end);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(handler);
        if (type == null) {
            mv.visitInsn(Opcodes.ATHROW);
        } else {
            mv.visitInsn(Opcodes.POP);
            mv.visitLdcInsn("handled");
            mv.visitInsn(Opcodes.ARETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** {@return a class holding only {@link #throwingInvokeSuspend}: no descriptor names Kotlin, absent here} */
    private static byte[] buildRunnable() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                return "java/lang/Object";
            }
        };
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, NAME + "Runnable", null, "java/lang/Object", null);
        throwingInvokeSuspend(cw);
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** A static invokeSuspend whose body throws a cancellation its Exception handler catches and answers. */
    private static void throwingInvokeSuspend(ClassWriter cw) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "invokeSuspend",
                "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        mv.visitCode();
        Label start = new Label();
        Label end = new Label();
        Label handler = new Label();
        mv.visitTryCatchBlock(start, end, handler, "java/lang/Exception");
        mv.visitLabel(start);
        mv.visitTypeInsn(Opcodes.NEW, "java/util/concurrent/CancellationException");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/concurrent/CancellationException", "<init>", "()V", false);
        mv.visitInsn(Opcodes.ATHROW);
        mv.visitLabel(end);
        mv.visitLabel(handler);
        mv.visitInsn(Opcodes.POP);
        mv.visitLdcInsn("handled");
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** Weaves through the weaver's own class visitor, as the agent does. */
    private static byte[] weave(byte[] source) {
        ClassWriter woven = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, woven) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                return CoroutineCatchWeaver.suspendShaped(name, descriptor)
                        ? new CoroutineCatchWeaver.HandlerVisitor(delegate, "se/deversity/asynctest/AgentCoroutineHooks",
                                "GeneratedSuspendShapes." + name)
                        : delegate;
            }
        };
        new ClassReader(source).accept(visitor, 0);
        return woven.toByteArray();
    }

    /** {@return each method's instructions from its handler on: opcodes, and the hook call by name} */
    private static Map<String, List<String>> calls(byte[] woven) {
        Map<String, List<String>> calls = new LinkedHashMap<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor,
                                             String signature, String[] exceptions) {
                List<String> seen = new ArrayList<>();
                if (!"<init>".equals(method)) {
                    calls.put(method, seen);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    private final List<Label> handlers = new ArrayList<>();
                    private boolean inHandler;

                    @Override
                    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                        handlers.add(handler);
                    }

                    @Override
                    public void visitLabel(Label label) {
                        inHandler |= handlers.contains(label);
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (inHandler && opcode != Opcodes.ARETURN) {
                            seen.add(opcode == Opcodes.DUP ? "DUP" : opcode == Opcodes.POP ? "POP"
                                    : opcode == Opcodes.ATHROW ? "ATHROW" : String.valueOf(opcode));
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (inHandler && !"handled".equals(value)) {
                            seen.add("LDC");
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called, String desc,
                                                boolean isInterface) {
                        if (inHandler) {
                            seen.add("INVOKESTATIC " + owner + "." + called + desc);
                        }
                    }
                };
            }
        }, 0);
        return calls;
    }
}
