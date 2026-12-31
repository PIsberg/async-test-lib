package se.deversity.asynctest.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.Attribute;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.TypePath;
import net.bytebuddy.pool.TypePool;

/** Buffers method visitor actions and records calls to wait and local methods. */
final class BufferedMethod extends MethodVisitor {
    private final int access;
    private final String name;
    private final String descriptor;
    private final @org.jspecify.annotations.Nullable String signature;
    private final String @org.jspecify.annotations.Nullable [] exceptions;
    private final String ownerInternalName;
    private final TypePool typePool;
    private final Map<String, Boolean> related;

    private boolean directlyWaits;
    /** The name of every method called, whatever its owner (#1732). */
    private final Set<String> calledNames = new HashSet<>();
    private final Set<String> calledLocalMethods = new HashSet<>();
    private final List<Consumer<MethodVisitor>> actions = new ArrayList<>();

    BufferedMethod(int access, String name, String descriptor,
                   @org.jspecify.annotations.Nullable String signature,
                   String @org.jspecify.annotations.Nullable [] exceptions,
                   String ownerInternalName,
                   TypePool typePool,
                   Map<String, Boolean> related) {
        super(Opcodes.ASM9);
        this.access = access;
        this.name = name;
        this.descriptor = descriptor;
        this.signature = signature;
        this.exceptions = exceptions == null ? null : exceptions.clone();
        this.ownerInternalName = ownerInternalName;
        this.typePool = typePool;
        this.related = related;
    }

    boolean directlyWaits() {
        return directlyWaits;
    }

    /** {@return whether this method may call one of {@code names}, going by the name alone} */
    boolean callsAnyOf(Set<String> names) {
        return !Collections.disjoint(calledNames, names);
    }

    Set<String> calledLocalMethods() {
        return calledLocalMethods;
    }

    String methodKey() {
        return name + descriptor;
    }

    int access() {
        return access;
    }

    String name() {
        return name;
    }

    String descriptor() {
        return descriptor;
    }

    @org.jspecify.annotations.Nullable String signature() {
        return signature;
    }

    String @org.jspecify.annotations.Nullable [] exceptions() {
        return exceptions == null ? null : exceptions.clone(); // NOPMD - null is ASM's "no throws clause"
    }

    void replay(MethodVisitor target) {
        for (Consumer<MethodVisitor> action : actions) {
            action.accept(target);
        }
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                boolean isInterface) {
        calledNames.add(name);
        if ("java/lang/Object".equals(owner) && "wait".equals(name)) {
            directlyWaits = true;
        } else if (owner.equals(ownerInternalName)) {
            calledLocalMethods.add(name + descriptor);
        } else if (WaitingMethods.reachesWaitingMethod(owner, name + descriptor, typePool, related)) {
            directlyWaits = true;
        }
        actions.add(mv -> mv.visitMethodInsn(opcode, owner, name, descriptor, isInterface));
    }

    @Override
    public void visitInsn(int opcode) {
        actions.add(mv -> mv.visitInsn(opcode));
    }

    @Override
    public void visitIntInsn(int opcode, int operand) {
        actions.add(mv -> mv.visitIntInsn(opcode, operand));
    }

    @Override
    public void visitVarInsn(int opcode, int varIndex) {
        actions.add(mv -> mv.visitVarInsn(opcode, varIndex));
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
        actions.add(mv -> mv.visitTypeInsn(opcode, type));
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        actions.add(mv -> mv.visitFieldInsn(opcode, owner, name, descriptor));
    }

    @Override
    public void visitInvokeDynamicInsn(String name, String descriptor,
                                       Handle bootstrapMethodHandle,
                                       Object... bootstrapMethodArguments) {
        Object[] clonedArguments = bootstrapMethodArguments == null
                ? null : bootstrapMethodArguments.clone();
        actions.add(mv -> mv.visitInvokeDynamicInsn(name, descriptor,
                bootstrapMethodHandle, clonedArguments));
    }

    @Override
    public void visitJumpInsn(int opcode, Label label) {
        actions.add(mv -> mv.visitJumpInsn(opcode, label));
    }

    @Override
    public void visitLabel(Label label) {
        actions.add(mv -> mv.visitLabel(label));
    }

    @Override
    public void visitLdcInsn(Object value) {
        actions.add(mv -> mv.visitLdcInsn(value));
    }

    @Override
    public void visitIincInsn(int varIndex, int increment) {
        actions.add(mv -> mv.visitIincInsn(varIndex, increment));
    }

    @Override
    public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
        Label[] clonedLabels = labels == null ? null : labels.clone();
        actions.add(mv -> mv.visitTableSwitchInsn(min, max, dflt, clonedLabels));
    }

    @Override
    public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
        int[] clonedKeys = keys == null ? null : keys.clone();
        Label[] clonedLabels = labels == null ? null : labels.clone();
        actions.add(mv -> mv.visitLookupSwitchInsn(dflt, clonedKeys, clonedLabels));
    }

    @Override
    public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
        actions.add(mv -> mv.visitMultiANewArrayInsn(descriptor, numDimensions));
    }

    @Override
    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
        actions.add(mv -> mv.visitTryCatchBlock(start, end, handler, type));
    }

    @Override
    public void visitLocalVariable(String name, String descriptor, String signature,
                                   Label start, Label end, int index) {
        actions.add(mv -> mv.visitLocalVariable(name, descriptor, signature, start, end, index));
    }

    @Override
    public void visitLineNumber(int line, Label start) {
        actions.add(mv -> mv.visitLineNumber(line, start));
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
        actions.add(mv -> mv.visitMaxs(maxStack, maxLocals));
    }

    @Override
    public void visitEnd() {
        actions.add(MethodVisitor::visitEnd);
    }

    @Override
    public void visitParameter(String name, int access) {
        actions.add(mv -> mv.visitParameter(name, access));
    }

    @Override
    public void visitAnnotableParameterCount(int parameterCount, boolean visible) {
        actions.add(mv -> mv.visitAnnotableParameterCount(parameterCount, visible));
    }

    @Override
    public void visitAttribute(Attribute attribute) {
        actions.add(mv -> mv.visitAttribute(attribute));
    }

    @Override
    public void visitCode() {
        actions.add(MethodVisitor::visitCode);
    }

    @Override
    public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
        Object[] clonedLocal = local == null ? null : local.clone();
        Object[] clonedStack = stack == null ? null : stack.clone();
        actions.add(mv -> mv.visitFrame(type, numLocal, clonedLocal, numStack, clonedStack));
    }

    @Override
    public AnnotationVisitor visitAnnotationDefault() {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        actions.add(mv -> av.replay(mv.visitAnnotationDefault()));
        return av;
    }

    @Override
    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        actions.add(mv -> av.replay(mv.visitAnnotation(descriptor, visible)));
        return av;
    }

    @Override
    public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath,
                                                 String descriptor, boolean visible) {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        actions.add(mv -> av.replay(mv.visitTypeAnnotation(typeRef, typePath, descriptor, visible)));
        return av;
    }

    @Override
    public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor,
                                                      boolean visible) {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        actions.add(mv -> av.replay(mv.visitParameterAnnotation(parameter, descriptor, visible)));
        return av;
    }

    @Override
    public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath,
                                                 String descriptor, boolean visible) {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        actions.add(mv -> av.replay(mv.visitInsnAnnotation(typeRef, typePath, descriptor, visible)));
        return av;
    }

    @Override
    public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath,
                                                     String descriptor, boolean visible) {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        actions.add(mv -> av.replay(mv.visitTryCatchAnnotation(typeRef, typePath, descriptor, visible)));
        return av;
    }

    @Override
    public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath,
                                                          Label[] start, Label[] end,
                                                          int[] index, String descriptor,
                                                          boolean visible) {
        BufferedAnnotationVisitor av = new BufferedAnnotationVisitor();
        Label[] clonedStart = start == null ? null : start.clone();
        Label[] clonedEnd = end == null ? null : end.clone();
        int[] clonedIndex = index == null ? null : index.clone();
        actions.add(mv -> av.replay(mv.visitLocalVariableAnnotation(typeRef, typePath,
                clonedStart, clonedEnd, clonedIndex, descriptor, visible)));
        return av;
    }
}
