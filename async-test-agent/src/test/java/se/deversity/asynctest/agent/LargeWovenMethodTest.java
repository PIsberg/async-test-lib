package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A method that weaving grows past 32 KB is woven, however many locals and branches it has (#1992).
 * A jump that no longer fits in 16 bits makes ASM rewrite the method with wide jumps and recompute
 * its frames, and ASM 9.9 caps that work at 100 million operations and 10 MB per method. Neo4j
 * 2026.10.2's {@code LogicalPlan2PlanDescription}, a 29,500-byte Scala method, needed between 1 and
 * 2 billion operations and between 64 and 256 MB under {@code fields=true}, failed with
 * "LimitExceededException: Too many operations", and the whole class stayed unwoven.
 */
class LargeWovenMethodTest {

    private static final String OWNER = "com/example/agentfixture/LargeBranchyMethod";
    private static final int READS = 1500;
    private static final int LOCALS = 200;

    @Test
    void theAgentsByteBuddyWeavesAMethodThatGrowsPastItsJumpRange() {
        assertEquals(READS, fieldReadHooksIn(weave(List.of(AsyncTestAgent.fieldWeaving()))),
                "every field read of the method is woven: the class did not stay unwoven");
    }

    @Test
    void theFieldWeaversBufferTakesAMethodAnEarlierTransformerGrewPastItsJumpRange() {
        // The field weaver buffers the class as it is handed over and reads it back (#1191). A
        // wrapper visited later (an earlier transformer, or a weaver inserting calls) hands it the
        // method already past 32 KB, so the buffer rewrites the wide jumps itself.
        assertEquals(READS, fieldReadHooksIn(weave(List.of(AsyncTestAgent.fieldWeaving(), new Padding()))),
                "every field read of the method is woven");
    }

    /** Puts {@value #PADDING} NOPs in front of every field read, as a transformer that adds code might. */
    private static final class Padding extends AsmVisitorWrapper.AbstractBase {
        private static final int PADDING = 20;

        @Override
        public net.bytebuddy.jar.asm.ClassVisitor wrap(TypeDescription instrumentedType,
                                                       net.bytebuddy.jar.asm.ClassVisitor classVisitor,
                                                       net.bytebuddy.implementation.Implementation.Context context,
                                                       TypePool typePool,
                                                       net.bytebuddy.description.field.FieldList<
                                                               net.bytebuddy.description.field.FieldDescription.InDefinedShape> fields,
                                                       net.bytebuddy.description.method.MethodList<?> methods,
                                                       int writerFlags, int readerFlags) {
            return new net.bytebuddy.jar.asm.ClassVisitor(net.bytebuddy.jar.asm.Opcodes.ASM9, classVisitor) {
                @Override
                public net.bytebuddy.jar.asm.MethodVisitor visitMethod(int access, String name, String descriptor,
                                                                      String signature, String[] exceptions) {
                    return new net.bytebuddy.jar.asm.MethodVisitor(net.bytebuddy.jar.asm.Opcodes.ASM9,
                            super.visitMethod(access, name, descriptor, signature, exceptions)) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String field, String desc) {
                            for (int i = 0; i < PADDING; i++) {
                                super.visitInsn(net.bytebuddy.jar.asm.Opcodes.NOP);
                            }
                            super.visitFieldInsn(opcode, owner, field, desc);
                        }
                    };
                }
            };
        }
    }

    private static byte[] weave(List<AsmVisitorWrapper> wrappers) {
        byte[] original = largeBranchyMethod();
        ClassFileLocator locator = new ClassFileLocator.Compound(
                ClassFileLocator.Simple.of(OWNER.replace('/', '.'), original),
                ClassFileLocator.ForClassLoader.ofSystemLoader());
        TypeDescription type = TypePool.Default.of(locator).describe(OWNER.replace('/', '.')).resolve();
        DynamicType.Builder<?> builder = AsyncTestAgent.byteBuddy().decorate(type, locator);
        for (AsmVisitorWrapper wrapper : wrappers) {
            builder = builder.visit(wrapper);
        }
        return builder.make().getBytes();
    }

    private static int fieldReadHooksIn(byte[] woven) {
        int[] hooks = {0};
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!"run".equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        if ("se/deversity/asynctest/telemetry/TelemetryRegistry".equals(owner)
                                && "recordAccess".equals(hook)) {
                            hooks[0]++;
                        }
                    }
                };
            }
        }, 0);
        return hooks[0];
    }

    /**
     * {@return a class whose {@code run(int)} keeps {@value #LOCALS} int locals and reads a field
     * {@value #READS} times, each read deciding a branch, all of it under one jump that the woven
     * reads push past 32 KB}
     */
    private static byte[] largeBranchyMethod() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, OWNER, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE, "f", "I", null, null).visitEnd();
        MethodVisitor run = writer.visitMethod(Opcodes.ACC_PUBLIC, "run", "(I)I", null, null);
        run.visitCode();
        for (int i = 0; i < LOCALS; i++) {
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, 2 + i);
        }
        Label end = new Label();
        run.visitVarInsn(Opcodes.ILOAD, 1);
        run.visitJumpInsn(Opcodes.IFEQ, end);
        for (int i = 0; i < READS; i++) {
            Label skip = new Label();
            run.visitVarInsn(Opcodes.ALOAD, 0);
            run.visitFieldInsn(Opcodes.GETFIELD, OWNER, "f", "I");
            run.visitJumpInsn(Opcodes.IFEQ, skip);
            run.visitIincInsn(2 + i % LOCALS, 1);
            run.visitLabel(skip);
        }
        run.visitLabel(end);
        run.visitVarInsn(Opcodes.ILOAD, 1);
        run.visitInsn(Opcodes.IRETURN);
        run.visitMaxs(0, 0);
        run.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
