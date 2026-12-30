package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.ConstantDynamic;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A class JaCoCo's agent instrumented first is woven for its own accesses and not for JaCoCo's.
 *
 * <p>JaCoCo marks what ran in a {@code boolean[]} all threads share, with no lock: each probe is a store of
 * {@code true}. With {@code arrays=true} each was recorded, and a correct class under a coverage run was reported as
 * {@code boolean[4]: written by 5 threads with no lock}. The classes here have the shapes JaCoCo 0.8.16 writes, one for
 * class files up to Java 10 and one for later ones.
 */
class JacocoProbesWeavingTest {

    private static final String NAME = "com/example/covered/Half";
    private static final String INIT = "$jacocoInit";
    private static final String DATA = "$jacocoData";

    /** {@code static void half(int[] own, int i)}: a probe, {@code own[i] = 1}, and two more probes. */
    private static byte[] covered(boolean condy) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(condy ? Opcodes.V17 : Opcodes.V1_8, Opcodes.ACC_PUBLIC, NAME, null, "java/lang/Object", null);
        MethodVisitor half = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "half", "([II)V", null, null);
        half.visitCode();
        if (condy) {
            half.visitLdcInsn(new ConstantDynamic(DATA, "Ljava/lang/Object;", new Handle(Opcodes.H_INVOKESTATIC, NAME, INIT,
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)[Z", false)));
            half.visitTypeInsn(Opcodes.CHECKCAST, "[Z");
        } else {
            half.visitMethodInsn(Opcodes.INVOKESTATIC, NAME, INIT, "()[Z", false);
        }
        half.visitVarInsn(Opcodes.ASTORE, 2);
        probe(half, 3);
        half.visitVarInsn(Opcodes.ALOAD, 0);
        half.visitVarInsn(Opcodes.ILOAD, 1);
        half.visitInsn(Opcodes.ICONST_1);
        half.visitInsn(Opcodes.IASTORE);
        probe(half, 100);
        probe(half, 40_000);
        half.visitInsn(Opcodes.RETURN);
        half.visitMaxs(0, 0);
        half.visitEnd();
        if (!condy) {
            writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_TRANSIENT | Opcodes.ACC_SYNTHETIC, DATA, "[Z",
                    null, null).visitEnd();
            MethodVisitor init = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, INIT, "()[Z",
                    null, null);
            init.visitCode();
            init.visitFieldInsn(Opcodes.GETSTATIC, NAME, DATA, "[Z");
            init.visitInsn(Opcodes.DUP);
            Label known = new Label();
            init.visitJumpInsn(Opcodes.IFNONNULL, known);
            init.visitInsn(Opcodes.POP);
            init.visitIntInsn(Opcodes.BIPUSH, 101);
            init.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_BOOLEAN);
            init.visitInsn(Opcodes.DUP);
            init.visitFieldInsn(Opcodes.PUTSTATIC, NAME, DATA, "[Z");
            init.visitLabel(known);
            init.visitInsn(Opcodes.ARETURN);
            init.visitMaxs(0, 0);
            init.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** What JaCoCo's {@code ProbeInserter} writes for one probe. */
    private static void probe(MethodVisitor method, int id) {
        method.visitVarInsn(Opcodes.ALOAD, 2);
        if (id <= 5) {
            method.visitInsn(Opcodes.ICONST_0 + id);
        } else if (id <= Byte.MAX_VALUE) {
            method.visitIntInsn(Opcodes.BIPUSH, id);
        } else {
            method.visitLdcInsn(id);
        }
        method.visitInsn(Opcodes.ICONST_1);
        method.visitInsn(Opcodes.BASTORE);
    }

    /** {@return the calls into the library that weaving {@code original} put in, as {@code method:hook}} */
    private static List<String> hooksIn(byte[] original, AsmVisitorWrapper weaver) {
        ClassFileLocator locator = ClassFileLocator.Simple.of(NAME.replace('/', '.'), original);
        byte[] woven = new ByteBuddy()
                .redefine(TypePool.Default.of(new ClassFileLocator.Compound(locator, ClassFileLocator.ForClassLoader.ofSystemLoader()))
                        .describe(NAME.replace('/', '.')).resolve(), locator)
                .visit(weaver).make().getBytes();
        List<String> hooks = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc, boolean isInterface) {
                        if (owner.startsWith("se/deversity/asynctest/")) {
                            hooks.add(name + ":" + hook);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        return hooks;
    }

    @Test
    @DisplayName("a probe's store is not recorded, and the class's own store between two probes is")
    void probesAreNotTheProgramsStores() {
        assertEquals(List.of("half:arrayWrite"), hooksIn(covered(true), ArrayAccessWeaver.visitor()), "Java 11 and later");
        assertEquals(List.of("half:arrayWrite"), hooksIn(covered(false), ArrayAccessWeaver.visitor()), "up to Java 10");
    }

    @Test
    @DisplayName("nor is the field JaCoCo adds for the array, which threads may both fill")
    void norIsTheFieldThatHoldsThem() {
        assertEquals(List.of(), hooksIn(covered(false), AsyncTestAgent.fieldWeaving()));
    }

    @Test
    @DisplayName("JaCoCo's own runtime is not woven: a hook in it would be reached from inside every hook")
    void theRuntimeIsLeftAlone() {
        assertFalse(FieldAccessWeaver.shouldWeave("org/jacoco/agent/rt/internal_0d33b58/core/runtime/RuntimeData"));
    }
}
