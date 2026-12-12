package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.TypePath;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

/**
 * Drops a local variable entry or a local variable type annotation whose range starts or ends at a
 * label the method never placed, before a weaver buffers the class and reads it back (#2024).
 *
 * <p>A range may end inside an instruction: javac attached two {@code @Nullable} annotations of a
 * lambda to Calcite 1.42.0's {@code SqlFunctions.<clinit>}, ending at offsets 54 and 63, each inside
 * an instruction. ASM reads the range and makes a label for its end, but labels are placed only at
 * instruction boundaries, so that label never reaches the writer, which then writes its offset as 0.
 * The length {@code 0 - start} wraps to {@code 65536 - start}, and reading the buffer back fails
 * with "Index 65536 out of bounds", leaving the whole class unwoven. Neither entry is visible at run
 * time: no reflection API returns a local variable's type annotations, and the table only names
 * locals for a debugger, so dropping the malformed ones changes nothing the woven code does.
 */
final class StrayCodeLabels extends ClassVisitor {

    /**
     * {@return a visitor that hands {@code next} the class without its stray ranges}
     *
     * @param next where the class goes, a weaver's buffer
     */
    static ClassVisitor dropping(ClassVisitor next) {
        return new StrayCodeLabels(next);
    }

    private StrayCodeLabels(ClassVisitor next) {
        super(Opcodes.ASM9, next);
    }

    @Override
    public @Nullable MethodVisitor visitMethod(int access, String name, String descriptor,
                                               @Nullable String signature,
                                               String @Nullable [] exceptions) {
        MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
        return next == null ? null : new PlacedLabels(next);
    }

    /** Remembers the labels the code placed; the ranges come after the code, so every one is known. */
    private static final class PlacedLabels extends MethodVisitor {
        private final Set<Label> placed = new HashSet<>();

        PlacedLabels(MethodVisitor next) {
            super(Opcodes.ASM9, next);
        }

        @Override
        public void visitLabel(Label label) {
            placed.add(label);
            super.visitLabel(label);
        }

        @Override
        public void visitLocalVariable(String name, String descriptor, @Nullable String signature,
                                       Label start, Label end, int index) {
            if (placed.contains(start) && placed.contains(end)) {
                super.visitLocalVariable(name, descriptor, signature, start, end, index);
            }
        }

        @Override
        public @Nullable AnnotationVisitor visitLocalVariableAnnotation(int typeRef,
                                                                        @Nullable TypePath typePath,
                                                                        Label[] start, Label[] end,
                                                                        int[] index, String descriptor,
                                                                        boolean visible) {
            for (int i = 0; i < start.length; i++) {
                if (!placed.contains(start[i]) || !placed.contains(end[i])) {
                    return null;
                }
            }
            return super.visitLocalVariableAnnotation(typeRef, typePath, start, end, index, descriptor, visible);
        }
    }
}
