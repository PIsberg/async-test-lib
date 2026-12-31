package se.deversity.asynctest.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/** Buffers annotation visitor actions so they can be replayed to another visitor. */
final class BufferedAnnotationVisitor extends AnnotationVisitor {
    private final List<Consumer<AnnotationVisitor>> actions = new ArrayList<>();

    BufferedAnnotationVisitor() {
        super(Opcodes.ASM9);
    }

    void replay(AnnotationVisitor target) {
        if (target != null) {
            for (Consumer<AnnotationVisitor> action : actions) {
                action.accept(target);
            }
        }
    }

    @Override
    public void visit(String name, Object value) {
        actions.add(av -> av.visit(name, value));
    }

    @Override
    public void visitEnum(String name, String descriptor, String value) {
        actions.add(av -> av.visitEnum(name, descriptor, value));
    }

    @Override
    public AnnotationVisitor visitAnnotation(String name, String descriptor) {
        BufferedAnnotationVisitor nested = new BufferedAnnotationVisitor();
        actions.add(av -> nested.replay(av.visitAnnotation(name, descriptor)));
        return nested;
    }

    @Override
    public AnnotationVisitor visitArray(String name) {
        BufferedAnnotationVisitor nested = new BufferedAnnotationVisitor();
        actions.add(av -> nested.replay(av.visitArray(name)));
        return nested;
    }

    @Override
    public void visitEnd() {
        actions.add(AnnotationVisitor::visitEnd);
    }
}
