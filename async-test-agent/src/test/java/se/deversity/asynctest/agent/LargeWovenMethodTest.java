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
import se.deversity.asynctest.AgentCollectionHooks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A method that weaving grows past 32 KB is woven, however many locals and branches it has (#1992).
 * A jump that no longer fits in 16 bits makes ASM rewrite the method with wide jumps and recompute
 * its frames, and ASM 9.11 (shaded by Byte Buddy) caps that work at 100 million operations and 10 MB
 * per method. Neo4j 2026.10.2's {@code LogicalPlan2PlanDescription}, a 29,500-byte Scala method,
 * needed between 1 and 2 billion operations and between 64 and 256 MB under {@code fields=true},
 * failed with "LimitExceededException: Too many operations", and the whole class stayed unwoven.
 *
 * <p>Each case has its own window: the method must pass 32 KB where the rewrite happens and stay
 * under 64 KB after everything the weavers add, about 20 bytes per field read for the field weaver.
 */
class LargeWovenMethodTest {

    private static final String OWNER = "com/example/agentfixture/LargeBranchyMethod";
    private static final int LOCALS = 200;

    @Test
    void theAgentsWriterRewritesAMethodWeavingGrewPastItsJumpRange() throws ReflectiveOperationException {
        // 1,500 reads: about 15.6 KB before weaving, about 45.6 KB after.
        byte[] woven = weave(1500, List.of(AsyncTestAgent.fieldWeaving()));
        assertEquals(1500, fieldReadHooksIn(woven), "every field read of the method is woven");
        assertRuns(woven);
    }

    @Test
    void theFieldWeaversBufferRewritesAMethodAnEarlierTransformerGrewPastItsJumpRange()
            throws ReflectiveOperationException {
        // The field weaver buffers the class as it is handed over and reads it back (#1191). A
        // wrapper visited later (an earlier transformer, or a weaver inserting calls) hands it the
        // method already past 32 KB: 1,000 reads and 28 NOPs each, about 38.6 KB, then 58.6 KB woven.
        byte[] woven = weave(1000, List.of(AsyncTestAgent.fieldWeaving(), new Padding(28)));
        assertEquals(1000, fieldReadHooksIn(woven), "every field read of the method is woven");
        assertRuns(woven);
    }

    @Test
    void theCollectionTablesBufferRewritesAMethodAnEarlierTransformerGrewPastItsJumpRange()
            throws ReflectiveOperationException {
        // The tables buffer the class for their poll verdicts (#1278) and add nothing to this
        // method, so the 1,500 reads and 20 NOPs each, about 45.6 KB, are written back as they came.
        List<AsmVisitorWrapper> wrappers =
                new ArrayList<>(CollectionAccessWeaver.substitutions(AgentCollectionHooks.class));
        wrappers.add(new Padding(20));
        byte[] woven = weave(1500, wrappers);
        assertEquals(1500, fieldReadsIn(woven), "the method is written back whole");
        assertRuns(woven);
    }

    @Test
    void aSynchronizedMethodThatOutgrowsItsJumpRangeAsABlockIsRewritten() throws ReflectiveOperationException {
        // The jump over 3,190 reads and 100 returns spans 32,703 bytes, 64 short of the limit, and a block lets its
        // monitor go before each return, two bytes more (#2113).
        byte[] original = largeBranchyMethod(3190, 100, Opcodes.ACC_SYNCHRONIZED);
        byte[] block = SynchronizedMethodBlocks.rewrite(original).orElseThrow();
        assertEquals(3190, fieldReadsIn(block), "the method is written back whole");
        assertRuns(block);
    }

    @Test
    void everyClassWriterOfTheAgentTakesTheRaisedLimits() throws IOException {
        // A buffer that reads a class back rewrites a method an earlier wrapper grew, so a new one
        // without the limits would bring #1992 back for whichever weaver it serves.
        Pattern writer = Pattern.compile("(FrameComputeLimits\\.raised\\()?new ClassWriter\\(");
        List<String> plain = new ArrayList<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : (Iterable<Path>) sources.filter(p -> p.toString().endsWith(".java"))::iterator) {
                Matcher matcher = writer.matcher(Files.readString(source));
                while (matcher.find()) {
                    if (matcher.group(1) == null) {
                        plain.add(source.getFileName().toString());
                    }
                }
            }
        }
        assertTrue(plain.isEmpty(), "every new ClassWriter( in the agent goes through FrameComputeLimits.raised: " + plain);
    }

    private static byte[] weave(int reads, List<AsmVisitorWrapper> wrappers) {
        byte[] original = largeBranchyMethod(reads);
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

    /** Defines the woven class and runs it both ways: the rewritten wide jumps and frames verify. */
    private static void assertRuns(byte[] woven) throws ReflectiveOperationException {
        Class<?> loaded = new ClassLoader(LargeWovenMethodTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(OWNER.replace('/', '.'), woven, 0, woven.length);
            }
        }.define();
        Object instance = loaded.getConstructor().newInstance();
        assertEquals(1, loaded.getMethod("run", int.class).invoke(instance, 1));
        assertEquals(0, loaded.getMethod("run", int.class).invoke(instance, 0));
    }

    private static int fieldReadsIn(byte[] woven) {
        int[] reads = {0};
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return "run".equals(name) ? new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String field, String desc) {
                        reads[0]++;
                    }
                } : null;
            }
        }, 0);
        return reads[0];
    }

    private static int fieldReadHooksIn(byte[] woven) {
        int[] hooks = {0};
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return "run".equals(name) ? new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        if ("se/deversity/asynctest/telemetry/TelemetryRegistry".equals(owner)
                                && "recordAccess".equals(hook)) {
                            hooks[0]++;
                        }
                    }
                } : null;
            }
        }, 0);
        return hooks[0];
    }

    /**
     * {@return a class whose {@code run(int)} keeps {@value #LOCALS} int locals and reads a field
     * {@code reads} times, each read deciding a branch, all of it under one jump from the start to
     * the end, and returns its argument}
     */
    private static byte[] largeBranchyMethod(int reads) {
        return largeBranchyMethod(reads, 0, 0);
    }

    /** As {@link #largeBranchyMethod(int)}, with {@code returns} more of 99 for the argument 99, and {@code flags} on the method. */
    private static byte[] largeBranchyMethod(int reads, int returns, int flags) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, OWNER, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE, "f", "I", null, null).visitEnd();
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        MethodVisitor run = writer.visitMethod(Opcodes.ACC_PUBLIC | flags, "run", "(I)I", null, null);
        run.visitCode();
        for (int i = 0; i < LOCALS; i++) {
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, 2 + i);
        }
        Label end = new Label();
        run.visitVarInsn(Opcodes.ILOAD, 1);
        run.visitJumpInsn(Opcodes.IFEQ, end);
        for (int i = 0; i < reads; i++) {
            Label skip = new Label();
            run.visitVarInsn(Opcodes.ALOAD, 0);
            run.visitFieldInsn(Opcodes.GETFIELD, OWNER, "f", "I");
            run.visitJumpInsn(Opcodes.IFEQ, skip);
            run.visitIincInsn(2 + i % LOCALS, 1);
            run.visitLabel(skip);
        }
        for (int i = 0; i < returns; i++) {
            Label on = new Label();
            run.visitVarInsn(Opcodes.ILOAD, 1);
            run.visitIntInsn(Opcodes.BIPUSH, 99);
            run.visitJumpInsn(Opcodes.IF_ICMPNE, on);
            run.visitVarInsn(Opcodes.ILOAD, 1);
            run.visitInsn(Opcodes.IRETURN);
            run.visitLabel(on);
        }
        run.visitLabel(end);
        run.visitVarInsn(Opcodes.ILOAD, 1);
        run.visitInsn(Opcodes.IRETURN);
        run.visitMaxs(0, 0);
        run.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** Puts NOPs in front of every field read, as a transformer that adds code might. */
    private static final class Padding extends AsmVisitorWrapper.AbstractBase {
        private final int nops;

        Padding(int nops) {
            this.nops = nops;
        }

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
                            for (int i = 0; i < nops; i++) {
                                super.visitInsn(net.bytebuddy.jar.asm.Opcodes.NOP);
                            }
                            super.visitFieldInsn(opcode, owner, field, desc);
                        }
                    };
                }
            };
        }
    }
}
