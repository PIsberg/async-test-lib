package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.Attribute;
import org.objectweb.asm.ByteVector;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.TypePath;
import org.objectweb.asm.TypeReference;
import se.deversity.asynctest.AgentCollectionHooks;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A class whose local variable type annotation starts or ends inside an instruction is woven, and
 * the class the agent hands back reads and loads (#2024). javac attached two {@code @Nullable}
 * annotations of a lambda to Calcite 1.42.0's {@code SqlFunctions.<clinit>}, ranges 8 to 63 and 54 to
 * 63, where 54 and 63 are each inside a {@code putstatic}. ASM reads such a range but never places
 * its label, and writes it as offset 0: a weaver that buffers the class failed to read its own buffer
 * back ("Failed to instrument ... ArrayIndexOutOfBoundsException: Index 65536") and left the class
 * unwoven, and every other mode handed the JVM a class no ASM reader after it could read.
 */
class StrayCodeLabelWeavingTest {

    private static final String OWNER = "com/example/agentfixture/StrayCodeLabels";
    private static final String STRAY_END = "Lcom/example/agentfixture/StrayEnd;";
    private static final String STRAY_BOTH = "Lcom/example/agentfixture/StrayBoth;";
    private static final String STRAY_START = "Lcom/example/agentfixture/StrayStart;";
    private static final String PLACED = "Lcom/example/agentfixture/Placed;";

    @Test
    void theFieldWeaverWeavesAClassWithAStrayRange() throws ReflectiveOperationException {
        assertWovenKeepingOnlyThePlacedRanges(weave(List.of(AsyncTestAgent.fieldWeaving())));
    }

    @Test
    void theCollectionTablesWeaveAClassWithAStrayRange() throws ReflectiveOperationException {
        assertWovenKeepingOnlyThePlacedRanges(
                weave(CollectionAccessWeaver.substitutions(AgentCollectionHooks.class)));
    }

    @Test
    void theDefaultModeHandsBackAClassAnAsmReaderCanRead() throws ReflectiveOperationException {
        // Nothing here buffers, so the agent itself never failed; the class it wrote still carried
        // the wrapped ranges for the next ASM reader to fail on.
        assertWovenKeepingOnlyThePlacedRanges(weave(List.of(PoolHandOffWeaver.INSTANCE, MonitorFieldWeaver.INSTANCE)));
    }

    @Test
    void aClassAnotherAgentAlreadyWroteWithAWrappedRangeIsWoven() throws ReflectiveOperationException {
        // What JaCoCo 0.8.16's Instrumenter does: read the class with ASM and write it back. Each end
        // it never placed goes out as offset 0, so the range ending inside the first SIPUSH (1 to 3)
        // ends at 65536, past the code, and Byte Buddy's own ClassReader failed on it before any
        // visitor ran (#2120). The other two come back as 0 to 0 and 0 to 9, on placed offsets:
        // readable, so kept, with ranges as wrong as the earlier writer made them.
        byte[] wrapped = asmRoundTrip(strayRanges());
        List<String> expected = List.of("stray annotation " + STRAY_BOTH, "stray annotation " + STRAY_START,
                "placed variable x", "placed annotation " + PLACED);
        assertWoven(weave(wrapped, List.of(AsyncTestAgent.fieldWeaving())), expected);
        assertWoven(weave(wrapped, CollectionAccessWeaver.substitutions(AgentCollectionHooks.class)), expected);
    }

    @Test
    void theRepairWalksInvisibleResourceRangesAndLongConstants() {
        // An invisible attribute, a resource variable target with two ranges, one wrapped, and a
        // long constant taking two pool entries: the parts of the walk the JaCoCo shape skips.
        byte[] stray = new ClassWriter(0) {
            byte[] build() {
                visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, OWNER, null, "java/lang/Object", null);
                MethodVisitor m = visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m", "()V", null, null);
                m.visitCode();
                m.visitLdcInsn(5_000_000_000L);
                m.visitInsn(Opcodes.POP2);
                m.visitInsn(Opcodes.RETURN);
                m.visitAttribute(new RawTypeAnnotations("RuntimeInvisibleTypeAnnotations", TypeReference.RESOURCE_VARIABLE,
                        new int[][] {{0, 3}, {3, 65_533}}, new String[] {STRAY_END}));
                m.visitMaxs(2, 1);
                m.visitEnd();
                visitEnd();
                return toByteArray();
            }
        }.build();
        assertThrows(RuntimeException.class, () -> readTheCode(stray), "ASM's own reader fails on the wrapped range");
        byte[] repaired = StrayCodeLabels.withoutStrayRanges(stray);
        assertNotSame(stray, repaired, "the annotation with a wrapped range is cut out");
        readTheCode(repaired);

        byte[] truncated = java.util.Arrays.copyOf(stray, stray.length - 5);
        assertSame(truncated, StrayCodeLabels.withoutStrayRanges(truncated),
                "a class file the walk cannot read is handed on as it is, for the reader to judge");
    }

    @Test
    void aClassWithNoTypeAnnotationIsHandedOnAsItIs() {
        byte[] plain = new ClassWriter(0) {
            byte[] plain() {
                visit(Opcodes.V17, Opcodes.ACC_PUBLIC, OWNER, null, "java/lang/Object", null);
                visitEnd();
                return toByteArray();
            }
        }.plain();
        assertSame(plain, StrayCodeLabels.withoutStrayRanges(plain),
                "a class with no type annotation is handed back as it came, not copied");
        byte[] wellFormed = strayRanges(new int[][] {{0, 2}, {2, 3}});
        assertSame(wellFormed, StrayCodeLabels.withoutStrayRanges(wellFormed),
                "ranges inside the code are left as they are");
    }

    private static void assertWovenKeepingOnlyThePlacedRanges(byte[] woven) throws ReflectiveOperationException {
        assertWoven(woven, List.of("placed variable x", "placed annotation " + PLACED));
    }

    /** Reads every method's code, which is where ASM makes the labels of a local variable annotation. */
    private static void readTheCode(byte[] classFile) {
        new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) { };
            }
        }, 0);
    }

    /** {@return {@code classFile} read by ASM and written back, as another ASM-based agent hands it on} */
    private static byte[] asmRoundTrip(byte[] classFile) {
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(classFile).accept(writer, 0);
        return writer.toByteArray();
    }

    private static void assertWoven(byte[] woven, List<String> expected) throws ReflectiveOperationException {
        List<String> seen = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLocalVariable(String local, String desc, String sig, Label start,
                                                   Label end, int index) {
                        seen.add(name + " variable " + local);
                    }

                    @Override
                    public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath,
                                                                          Label[] start, Label[] end,
                                                                          int[] index, String desc,
                                                                          boolean visible) {
                        seen.add(name + " annotation " + desc);
                        return null;
                    }
                };
            }
        }, 0);
        assertEquals(expected, seen,
                "the woven class reads back with its code; every range starting or ending inside an "
                        + "instruction, or past the code, is dropped and the readable ones are kept");
        Class<?> loaded = new ClassLoader(StrayCodeLabelWeavingTest.class.getClassLoader()) {
            Class<?> define() {
                return defineClass(OWNER.replace('/', '.'), woven, 0, woven.length);
            }
        }.define();
        loaded.getMethod("stray").invoke(null);
        loaded.getMethod("placed").invoke(null);
    }

    private static byte[] weave(List<AsmVisitorWrapper> wrappers) {
        return weave(strayRanges(), wrappers);
    }

    private static byte[] weave(byte[] original, List<AsmVisitorWrapper> wrappers) {
        ClassFileLocator locator = new ClassFileLocator.Compound(
                ClassFileLocator.Simple.of(OWNER.replace('/', '.'), original),
                ClassFileLocator.ForClassLoader.ofSystemLoader());
        TypeDescription type = TypePool.Default.of(locator).describe(OWNER.replace('/', '.')).resolve();
        // decorate, as premain does (#1467), with the agent's own Byte Buddy
        DynamicType.Builder<?> builder = AsyncTestAgent.byteBuddy().decorate(type, locator);
        for (AsmVisitorWrapper wrapper : wrappers) {
            builder = builder.visit(wrapper);
        }
        return builder.make().getBytes();
    }

    /**
     * {@return a class with a stray method, whose code is ICONST_0 POP SIPUSH POP SIPUSH POP RETURN
     * (offsets 0, 1, 2, 5, 6, 9, 10) and whose local variable annotations run 1 to 3 (the end inside
     * the first SIPUSH, as Calcite's 8 to 63), 3 to 7 (both inside one, as 54 to 63) and 7 to 9 (the
     * start inside the second), and a placed twin with a variable and an annotation on placed labels}
     */
    private static byte[] strayRanges() {
        return strayRanges(new int[][] {{1, 2}, {3, 4}, {7, 2}});
    }

    /** {@link #strayRanges()} with the stray method's annotation ranges given, start and length each. */
    private static byte[] strayRanges(int[][] ranges) {
        String[] descriptors = {STRAY_END, STRAY_BOTH, STRAY_START};
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, OWNER, null, "java/lang/Object", null);

        MethodVisitor stray = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "stray", "()V", null, null);
        stray.visitCode();
        stray.visitInsn(Opcodes.ICONST_0);
        stray.visitInsn(Opcodes.POP);
        stray.visitIntInsn(Opcodes.SIPUSH, 1000);
        stray.visitInsn(Opcodes.POP);
        stray.visitIntInsn(Opcodes.SIPUSH, 1000);
        stray.visitInsn(Opcodes.POP);
        stray.visitInsn(Opcodes.RETURN);
        stray.visitAttribute(new RawTypeAnnotations("RuntimeVisibleTypeAnnotations", TypeReference.LOCAL_VARIABLE,
                ranges, java.util.Arrays.copyOf(descriptors, ranges.length)));
        stray.visitMaxs(1, 1);
        stray.visitEnd();

        MethodVisitor placed = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "placed", "()V", null, null);
        Label start = new Label();
        Label end = new Label();
        placed.visitCode();
        placed.visitInsn(Opcodes.ICONST_0);
        placed.visitVarInsn(Opcodes.ISTORE, 0);
        placed.visitLabel(start);
        placed.visitVarInsn(Opcodes.ILOAD, 0);
        placed.visitInsn(Opcodes.POP);
        placed.visitInsn(Opcodes.RETURN);
        placed.visitLabel(end);
        placed.visitLocalVariable("x", "I", null, start, end, 0);
        placed.visitLocalVariableAnnotation(TypeReference.newTypeReference(TypeReference.LOCAL_VARIABLE).getValue(),
                null, new Label[] {start}, new Label[] {end}, new int[] {0}, PLACED, true).visitEnd();
        placed.visitMaxs(1, 1);
        placed.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * A RuntimeVisibleTypeAnnotations code attribute written byte for byte, the only way to place a
     * range inside an instruction: one local variable annotation of local 0 per range.
     */
    private static final class RawTypeAnnotations extends Attribute {
        private final int target;
        private final int[][] ranges;
        private final String[] descriptors;

        /**
         * One annotation per descriptor on local 0: with as many descriptors as ranges, one range
         * each; with one descriptor, one annotation spanning every range.
         */
        RawTypeAnnotations(String name, int target, int[][] ranges, String[] descriptors) {
            super(name);
            this.target = target;
            this.ranges = ranges;
            this.descriptors = descriptors;
        }

        @Override
        public boolean isCodeAttribute() {
            return true;
        }

        @Override
        protected ByteVector write(ClassWriter classWriter, byte[] code, int codeLength, int maxStack,
                                   int maxLocals) {
            ByteVector body = new ByteVector().putShort(descriptors.length);
            boolean spanning = descriptors.length == 1 && ranges.length > 1;
            for (int i = 0; i < descriptors.length; i++) {
                int[][] mine = spanning ? ranges : new int[][] {ranges[i]};
                body.putByte(target).putShort(mine.length);
                for (int[] range : mine) {
                    body.putShort(range[0]).putShort(range[1]).putShort(0);
                }
                body.putByte(0).putShort(classWriter.newUTF8(descriptors[i])).putShort(0);
            }
            return body;
        }
    }
}
