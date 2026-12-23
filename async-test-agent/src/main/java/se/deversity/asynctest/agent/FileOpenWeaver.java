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
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;

import java.util.Map;

/**
 * Tells the library which file a constructor opens, so a check and the {@code new FileOutputStream}
 * it decides reach {@code FileCheckThenActDetector} as the {@code Files} calls do (#2238).
 *
 * <p>The substitution table replaces a call with a static one, which a constructor call cannot be.
 * This visitor brackets it instead. For {@code FileOutputStream}, {@code FileWriter},
 * {@code PrintStream} and {@code PrintWriter}, which empty the file they open, and
 * {@code FileInputStream} and {@code FileReader}, which read it, around every {@code INVOKESPECIAL}
 * of a constructor whose first parameter is a {@code File} or a file name:
 * <ul>
 *   <li>Before the call, when the last of several parameters is the {@code boolean append}, a
 *       {@code DUP} of it and a call to {@code fileAppending}. Then a copy of the file: a
 *       {@code DUP} where it is the only argument, a {@code DUP2} and {@code POP} under one other,
 *       and a {@code DUP2_X1}, {@code POP2} and {@code DUP_X2} under two, and a call to
 *       {@code fileOpeningToWrite} or {@code fileOpeningToRead}, which takes it.</li>
 *   <li>After the call, a call to {@code fileOpened}, which takes nothing, so it reads the same
 *       whether the constructor ran for a {@code new} or as a subclass's {@code super(file)}.</li>
 * </ul>
 *
 * <p>No branch, no frame and no member, so only {@code maxStack} grows. Left out on purpose:
 * {@code RandomAccessFile}, whose constructor empties nothing and which code has to open before it
 * can take the {@code FileLock} that makes a check and a write correct, a stream built on a
 * {@code FileDescriptor}, which names no file, and a constructor reference such as
 * {@code FileOutputStream::new}.
 */
final class FileOpenWeaver implements AsmVisitorWrapper {

    private static final String APPENDING = "fileAppending";
    private static final String TO_WRITE = "fileOpeningToWrite";
    private static final String TO_READ = "fileOpeningToRead";
    private static final String OPENED = "fileOpened";

    private static final String TAKES_A_FILE = "(Ljava/lang/Object;)V";

    /** The hook that takes the file, by the class whose constructor opens it. */
    private static final Map<String, String> OPENERS = Map.of(
            "java/io/FileOutputStream", TO_WRITE,
            "java/io/FileWriter", TO_WRITE,
            "java/io/PrintStream", TO_WRITE,
            "java/io/PrintWriter", TO_WRITE,
            "java/io/FileInputStream", TO_READ,
            "java/io/FileReader", TO_READ);

    private final String hookOwner;

    private FileOpenWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the visitor, calling the file-opening hooks on {@code ioHooks}}
     *
     * @param ioHooks the class holding the hooks, resolved in the weaving class loader; one without
     *                them is a version skew between agent and library, refused here rather than woven
     *                into a call that would fail inside user code
     */
    static FileOpenWeaver of(Class<?> ioHooks) {
        try {
            ioHooks.getMethod(APPENDING, boolean.class);
            ioHooks.getMethod(TO_WRITE, Object.class);
            ioHooks.getMethod(TO_READ, Object.class);
            ioHooks.getMethod(OPENED);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no file-opening hook on " + ioHooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new FileOpenWeaver(Type.getInternalName(ioHooks));
    }

    @Override
    public int mergeWriter(int flags) {
        return flags | ClassWriter.COMPUTE_MAXS;
    }

    @Override
    public int mergeReader(int flags) {
        return flags;
    }

    @Override
    public ClassVisitor wrap(TypeDescription instrumentedType,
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
                return new BracketingVisitor(
                        super.visitMethod(access, name, descriptor, signature, exceptions), hookOwner);
            }
        };
    }

    /** Puts the hook calls around each constructor call that opens a file by name. */
    private static final class BracketingVisitor extends MethodVisitor {

        private final String hookOwner;

        BracketingVisitor(MethodVisitor delegate, String hookOwner) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            String opening = opcode == Opcodes.INVOKESPECIAL && "<init>".equals(name) ? OPENERS.get(owner) : null;
            if (opening == null || !takesAFile(descriptor)) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            Type[] arguments = Type.getArgumentTypes(descriptor);
            if (arguments[arguments.length - 1].getSort() == Type.BOOLEAN) {
                super.visitInsn(Opcodes.DUP);
                hook(APPENDING, "(Z)V");
            }
            copyTheFile(arguments.length);
            hook(opening, TAKES_A_FILE);
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            hook(OPENED, "()V");
        }

        /** {@return whether the first of at most three one-slot parameters is a file or its name} */
        private static boolean takesAFile(String descriptor) {
            if (!descriptor.startsWith("(Ljava/io/File;") && !descriptor.startsWith("(Ljava/lang/String;")) {
                return false;
            }
            Type[] arguments = Type.getArgumentTypes(descriptor);
            for (Type argument : arguments) {
                if (argument.getSize() != 1) {
                    return false;
                }
            }
            return arguments.length <= 3;
        }

        /** Leaves a copy of the first of {@code count} arguments on top of them, all in their order. */
        private void copyTheFile(int count) {
            switch (count) {
                case 1 -> super.visitInsn(Opcodes.DUP);       // f -> f, f
                case 2 -> {
                    super.visitInsn(Opcodes.DUP2);            // f, a -> f, a, f, a
                    super.visitInsn(Opcodes.POP);             //      -> f, a, f
                }
                default -> {
                    super.visitInsn(Opcodes.DUP2_X1);         // f, a, b -> a, b, f, a, b
                    super.visitInsn(Opcodes.POP2);            //         -> a, b, f
                    super.visitInsn(Opcodes.DUP_X2);          //         -> f, a, b, f
                }
            }
        }

        private void hook(String name, String descriptor) {
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, name, descriptor, false);
        }
    }
}
