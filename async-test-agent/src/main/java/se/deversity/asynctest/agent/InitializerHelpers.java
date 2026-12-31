package se.deversity.asynctest.agent;

import java.util.Deque;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ConstantDynamic;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/** Finds the methods of a class that run only inside its static initializer. */
final class InitializerHelpers {

    private InitializerHelpers() {
    }

    /** A static initializer as a caller key: its name plus its descriptor. */
    private static final String TYPE_INITIALIZER = "<clinit>()V";

    /**
     * {@return the private methods, as name plus descriptor, that only the class's static
     * initializer reaches, directly or through other such methods} (#1616)
     *
     * <p>They run inside the initializer, under the class's initialization lock, before another
     * thread can see what they built, as the initializer's own code does. A method is left out
     * when anything else in the class calls it, when the class hands it out as a method handle
     * (a method reference, for one), or when the class is in a nest: since Java 11 a nested class
     * calls its host's private methods directly, from code this analysis never reads. Leaving one
     * out weaves it as before, so the answer errs toward recording.
     *
     * @param bytes the class file
     */
    static Set<String> initializerOnlyHelpers(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        String self = reader.getClassName();
        Set<String> privateMethods = new HashSet<>();
        Map<String, Set<String>> callers = new HashMap<>();
        Set<String> handedOut = new HashSet<>();
        boolean[] inANest = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitNestHost(String nestHost) {
                inANest[0] = true;
            }

            @Override
            public void visitNestMember(String nestMember) {
                inANest[0] = true;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                String caller = name + descriptor;
                if ((access & Opcodes.ACC_PRIVATE) != 0) {
                    privateMethods.add(caller);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String callee,
                                                String calleeDescriptor, boolean isInterface) {
                        if (self.equals(owner)) {
                            callers.computeIfAbsent(callee + calleeDescriptor, k -> new HashSet<>())
                                    .add(caller);
                        }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String dynamicName, String dynamicDescriptor,
                                                       Handle bootstrap, Object... arguments) {
                        handOut(bootstrap);
                        for (Object argument : arguments) {
                            handOut(argument);
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        handOut(value);
                    }
                };
            }

            /* Marks a method of this class that a handle names, and anything a dynamic constant names. */
            private void handOut(Object constant) {
                if (constant instanceof Handle handle) {
                    if (self.equals(handle.getOwner())) {
                        handedOut.add(handle.getName() + handle.getDesc());
                    }
                } else if (constant instanceof ConstantDynamic dynamic) {
                    handOut(dynamic.getBootstrapMethod());
                    for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                        handOut(dynamic.getBootstrapMethodArgument(i));
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (inANest[0]) {
            return Set.of();
        }
        // The largest set whose every caller is the initializer or a member: a method that calls
        // itself, or two that call each other, stay in, which removing one at a time would lose.
        Set<String> spared = new HashSet<>();
        for (String method : privateMethods) {
            if (!TYPE_INITIALIZER.equals(method) && !handedOut.contains(method)
                    && callers.containsKey(method)) {
                spared.add(method);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = spared.removeIf(method -> {
                for (String caller : callers.getOrDefault(method, Set.of())) {
                    if (!TYPE_INITIALIZER.equals(caller) && !spared.contains(caller)) {
                        return true;
                    }
                }
                return false;
            });
        }
        // Of those, only what the initializer actually reaches: two private methods calling only
        // each other are dead code, not initializer code.
        Set<String> reached = new HashSet<>();
        Deque<String> work = new ArrayDeque<>();
        work.push(TYPE_INITIALIZER);
        while (!work.isEmpty()) {
            String caller = work.pop();
            for (String method : spared) {
                if (!reached.contains(method)
                        && callers.getOrDefault(method, Set.of()).contains(caller)) {
                    reached.add(method);
                    work.push(method);
                }
            }
        }
        return Set.copyOf(reached);
    }
}
