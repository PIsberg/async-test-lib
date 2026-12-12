package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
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
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A class whose code-level type annotation or local variable entry ends inside an instruction is
 * still woven (#2024). javac attached two {@code @Nullable} local variable annotations of a lambda to
 * Calcite 1.42.0's {@code SqlFunctions.<clinit>}, with ranges ending at offsets 54 and 63, both inside
 * an instruction. ASM reads such a range but never places its label, so a weaver that buffers the
 * class wrote it with an end offset of 0 and failed to read its own buffer back: "Failed to
 * instrument ... ArrayIndexOutOfBoundsException: Index 65536", and the whole class stayed unwoven.
 */
class StrayCodeLabelWeavingTest {

    private static final String OWNER = "com/example/agentfixture/StrayCodeLabels";
    private static final String MARK = "Lcom/example/agentfixture/Marked;";

    @Test
    void theFieldWeaverWeavesAClassWithAStrayRange() {
        assertWovenKeepingOnlyThePlacedRanges(weave(List.of(AsyncTestAgent.fieldWeaving())));
    }

    @Test
    void theCollectionTablesWeaveAClassWithAStrayRange() {
        assertWovenKeepingOnlyThePlacedRanges(
                weave(CollectionAccessWeaver.substitutions(AgentCollectionHooks.class)));
    }

    private static void assertWovenKeepingOnlyThePlacedRanges(byte[] woven) {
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
        assertEquals(List.of("placed variable x", "placed annotation " + MARK), seen,
                "the woven class reads back with its code; the ranges ending inside an instruction "
                        + "are dropped and the well-formed ones are kept");
    }

    private static byte[] weave(List<AsmVisitorWrapper> wrappers) {
        byte[] original = strayRanges();
        ClassFileLocator locator = new ClassFileLocator.Compound(
                ClassFileLocator.Simple.of(OWNER.replace('/', '.'), original),
                ClassFileLocator.ForClassLoader.ofSystemLoader());
        TypeDescription type = TypePool.Default.of(locator).describe(OWNER.replace('/', '.')).resolve();
        // decorate, as premain does (#1467)
        DynamicType.Builder<?> builder = new ByteBuddy().decorate(type, locator);
        for (AsmVisitorWrapper wrapper : wrappers) {
            builder = builder.visit(wrapper);
        }
        return builder.make().getBytes();
    }

    /**
     * {@return a class with a stray method, whose variable and type annotation ranges run from offset 1 to
     * offset 3, inside its SIPUSH, and a placed twin with the same entries on placed labels}
     */
    private static byte[] strayRanges() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, OWNER, null, "java/lang/Object", null);

        MethodVisitor stray = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "stray", "()V", null, null);
        stray.visitCode();
        stray.visitInsn(Opcodes.ICONST_0);
        stray.visitInsn(Opcodes.POP);
        stray.visitIntInsn(Opcodes.SIPUSH, 1000);
        stray.visitInsn(Opcodes.POP);
        stray.visitInsn(Opcodes.RETURN);
        stray.visitAttribute(new RawCodeAttribute("LocalVariableTable", cw -> new ByteVector()
                .putShort(1).putShort(1).putShort(2)
                .putShort(cw.newUTF8("y")).putShort(cw.newUTF8("I")).putShort(0)));
        stray.visitAttribute(new RawCodeAttribute("RuntimeVisibleTypeAnnotations", cw -> new ByteVector()
                .putShort(1)
                .putByte(TypeReference.LOCAL_VARIABLE).putShort(1).putShort(1).putShort(2).putShort(0)
                .putByte(0).putShort(cw.newUTF8(MARK)).putShort(0)));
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
                null, new Label[] {start}, new Label[] {end}, new int[] {0}, MARK, true).visitEnd();
        placed.visitMaxs(1, 1);
        placed.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    /** A code attribute written byte for byte, the only way to place a range inside an instruction. */
    private static final class RawCodeAttribute extends Attribute {
        private final Function<ClassWriter, ByteVector> body;

        RawCodeAttribute(String type, Function<ClassWriter, ByteVector> body) {
            super(type);
            this.body = body;
        }

        @Override
        public boolean isCodeAttribute() {
            return true;
        }

        @Override
        protected ByteVector write(ClassWriter classWriter, byte[] code, int codeLength, int maxStack,
                                   int maxLocals) {
            return body.apply(classWriter);
        }
    }
}
