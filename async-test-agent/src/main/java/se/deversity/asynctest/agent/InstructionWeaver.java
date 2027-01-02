package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;

/**
 * What the weavers share that look at the instructions of one method at a time. They add no branch and no member, so
 * frames stay valid and the writer is asked for the stack size alone.
 *
 * <p>Not {@code AsmVisitorWrapper.ForDeclaredMethods}: that one is not handed a lambda's synthetic body (#1250).
 */
abstract class InstructionWeaver implements AsmVisitorWrapper {

    /**
     * {@return the visitor that weaves a method on its way to {@code delegate}, or {@code delegate} to leave it alone}
     *
     * @param name     the method's name
     * @param delegate what the method is written to
     */
    abstract MethodVisitor weaving(String name, MethodVisitor delegate);

    @Override
    public final int mergeWriter(int flags) {
        return flags | ClassWriter.COMPUTE_MAXS;
    }

    @Override
    public final int mergeReader(int flags) {
        return flags;
    }

    @Override
    public final ClassVisitor wrap(TypeDescription instrumentedType,
                                   ClassVisitor classVisitor,
                                   Implementation.Context implementationContext,
                                   TypePool typePool,
                                   FieldList<FieldDescription.InDefinedShape> fields,
                                   MethodList<?> methods,
                                   int writerFlags,
                                   int readerFlags) {
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                return weaving(name, super.visitMethod(access, name, descriptor, signature, exceptions));
            }
        };
    }
}
