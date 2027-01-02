package se.deversity.asynctest.agent;

import java.lang.invoke.MethodHandle;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;

import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * Tells the library each time woven code copies a collection or a map: with a constructor of {@code java.util} that
 * takes the source alone, {@code new ArrayList<>(source)}, with a {@code copyOf} (#2374), or with one of Kotlin's own
 * such as {@code source.toList()}, matched by name since Kotlin may not be on the agent's class path (#2375). Each reads
 * the source in code no weaver sees.
 *
 * <p>Before the call it inserts {@code DUP} and an {@code INVOKESTATIC} of {@code copying(Object)V}. A second copy of
 * the source goes under what the call takes, {@code DUP_X2} for a constructor, whose two references to the new object
 * lie there, and {@code DUP} for a static call. After the call, {@code DUP2}, an {@code INVOKESTATIC} of
 * {@code copied(Object, Object)V}, {@code SWAP} and {@code POP} leave the new collection alone on the stack again. No
 * branch and no local variable is added, so frames stay valid and only {@code maxStack} grows.
 *
 * <p>A constructor gets what follows the call only where the two references are known to be there: its {@code NEW} was
 * followed by a {@code DUP} at once. A {@code super(source)} has one, {@code this}, and gets the first hook alone.
 *
 * <p>A reference to such a constructor or method, {@code ArrayList::new}, is called from a class the JVM makes and no
 * agent can weave. Its {@code invokedynamic} captures the constructor as a {@code MethodHandle}, pushed by an
 * {@code LDC} before it, and names {@code copy(MethodHandle, Object)}, which makes the call between the two hooks
 * (#2376). In a static initializer that is all that is woven, for a reference it keeps ({@link KeptReferences}).
 */
final class CollectionCopyWeaver extends InstructionWeaver {

    /** The class holding the hooks, resolved in the weaving class loader. */
    static final String HOOKS = "se.deversity.asynctest.AgentCopyHooks";

    private static final String JAVA_UTIL = "java/util/";

    /** What a copying constructor or method takes: its source, and nothing else. */
    private static final Set<String> SOURCES = Set.of(
            "(Ljava/util/Collection;)", "(Ljava/util/Map;)", "(Ljava/util/SortedSet;)", "(Ljava/util/SortedMap;)",
            "(Ljava/util/PriorityQueue;)", "(Ljava/util/EnumMap;)", "(Ljava/util/EnumSet;)");

    /** Kotlin's copies, which are static and take what they are called on as their one argument: by owner, the names. */
    private static final Map<String, Set<String>> KOTLIN = Map.of(
            "kotlin/collections/CollectionsKt", Set.of("toList", "toMutableList", "toSet", "toMutableSet", "toHashSet",
                    "sorted", "reversed", "distinct"),
            "kotlin/collections/MapsKt", Set.of("toMap", "toMutableMap", "toSortedMap"));

    private static final Set<String> KOTLIN_SOURCES = Set.of(
            "(Ljava/lang/Iterable;)", "(Ljava/util/Collection;)", "(Ljava/util/Map;)");

    private final String hookOwner;

    private CollectionCopyWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks, resolved in the weaving class loader; one missing them is a version
     *              skew between agent and library, refused here rather than woven into a call that would fail inside
     *              user code
     */
    static CollectionCopyWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod("copying", Object.class);
            hooks.getMethod("copied", Object.class, Object.class);
            hooks.getMethod("copy", MethodHandle.class, Object.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no copy hooks on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new CollectionCopyWeaver(Type.getInternalName(hooks));
    }

    @Override
    MethodVisitor weaving(String name, MethodVisitor delegate) {
        CopyVisitor copies = new CopyVisitor(delegate, hookOwner);
        // No other thread reads what a static initializer builds, as for its other collection calls.
        return "<clinit>".equals(name) ? new KeptReferences(delegate, copies, CopyVisitor::names) : copies;
    }

    private static final class CopyVisitor extends MethodVisitor {

        private final String hookOwner;

        /** The {@code new} expressions not yet initialised, innermost first: the type, or "" when no {@code DUP} followed. */
        private final Deque<String> open = new ArrayDeque<>();

        /** The type of the {@code NEW} that was the instruction before this one, or "". */
        private String justOpened = "";

        CopyVisitor(MethodVisitor delegate, String hookOwner) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
        }

        /** {@return whether this is a method reference to a copying constructor or method} */
        static boolean names(Handle bootstrap, Object[] arguments) {
            Handle named = LambdaImplementations.replaceableImplementation(bootstrap, arguments);
            return named != null && copies(named);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            super.visitTypeInsn(opcode, type);
            if (opcode == Opcodes.NEW) {
                open.push("");
                justOpened = type;
            } else {
                justOpened = "";
            }
        }

        @Override
        public void visitInsn(int opcode) {
            super.visitInsn(opcode);
            if (opcode == Opcodes.DUP && !justOpened.isEmpty()) {
                open.pop();
                open.push(justOpened);
            }
            justOpened = "";
        }

        // Every other instruction that can come first in the arguments. ecj leaves the DUP out when nothing uses the new
        // object, and the DUP of an assignment in the arguments is not that one.

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            justOpened = "";
            super.visitVarInsn(opcode, varIndex);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            justOpened = "";
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitLdcInsn(Object value) {
            justOpened = "";
            super.visitLdcInsn(value);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            justOpened = "";
            super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap, Object... arguments) {
            justOpened = "";
            if (!descriptor.startsWith("()") || !names(bootstrap, arguments)) {
                super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
                return;
            }
            Object[] redirected = arguments.clone();
            redirected[1] = new Handle(Opcodes.H_INVOKESTATIC, hookOwner, "copy",
                    "(Ljava/lang/invoke/MethodHandle;Ljava/lang/Object;)Ljava/lang/Object;", false);
            super.visitLdcInsn(arguments[1]);
            super.visitInvokeDynamicInsn(name, "(Ljava/lang/invoke/MethodHandle;" + descriptor.substring(1), bootstrap, redirected);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            justOpened = "";
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            justOpened = "";
            boolean constructor = opcode == Opcodes.INVOKESPECIAL && "<init>".equals(name);
            // Nothing open: a super(...) or this(...).
            String opened = constructor && !open.isEmpty() ? open.pop() : "";
            if (!copies(opcode, owner, name, descriptor)) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            super.visitInsn(Opcodes.DUP);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, "copying", "(Ljava/lang/Object;)V", false);
            if (constructor && !opened.equals(owner)) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                return;
            }
            super.visitInsn(constructor ? Opcodes.DUP_X2 : Opcodes.DUP);
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            super.visitInsn(Opcodes.DUP2);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, "copied", "(Ljava/lang/Object;Ljava/lang/Object;)V", false);
            super.visitInsn(Opcodes.SWAP);
            super.visitInsn(Opcodes.POP);
        }
    }

    private static boolean copies(Handle named) {
        int opcode = named.getTag() == Opcodes.H_NEWINVOKESPECIAL ? Opcodes.INVOKESPECIAL
                : named.getTag() == Opcodes.H_INVOKESTATIC ? Opcodes.INVOKESTATIC : Opcodes.NOP;
        return copies(opcode, named.getOwner(), named.getName(), named.getDesc());
    }

    /** {@return whether the call copies its one argument, a collection or a map, into a new one of {@code java.util}} */
    static boolean copies(int opcode, String owner, String name, String descriptor) {
        String source = descriptor.substring(0, descriptor.indexOf(')') + 1);
        if (opcode == Opcodes.INVOKESTATIC && !"copyOf".equals(name)) {
            return KOTLIN.getOrDefault(owner, Set.of()).contains(name) && KOTLIN_SOURCES.contains(source);
        }
        return (opcode == Opcodes.INVOKESTATIC || (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(name)))
                && owner.startsWith(JAVA_UTIL) && SOURCES.contains(source);
    }
}
