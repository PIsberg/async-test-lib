package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedSessionCaller;
import net.bytebuddy.ByteBuddy;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Which methods {@link PooledUseWeaver} marks (#2207): one left out is a use nobody hears of, and one
 * too many reports a caller that only logs, compares or closes what it gave back.
 */
class PooledUseWeaverTest {

    @Test
    void onlyAMethodThatUsesTheObjectIsMarked() {
        assertEquals(Set.of("query", "execute", "reset"), marked(ReturnedSessionCaller.Session.class));
        assertEquals(Set.of("work", "close", "getAll", "shared", "inherited"), marked(Shapes.class));
    }

    @Test
    void aLibraryWithoutTheHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> PooledUseWeaver.of(Object.class));
    }

    /** Every kind of method the matcher has to tell apart. */
    @SuppressWarnings({"unused", "removal", "deprecation"})
    abstract static class Shapes implements Comparable<Shapes>, Inherits {
        private int value;

        Shapes() {
            value = 1;
        }

        static void helper() { }

        private void step() { }

        abstract void declaredOnly();

        native void elsewhere();

        public int getValue() {
            return value;
        }

        public boolean isOpen() {
            return value > 0;
        }

        public void setValue(int value) {
            this.value = value;
        }

        public void close() { }

        @Override
        public String toString() {
            return "shapes";
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }

        @Override
        public int hashCode() {
            return 1;
        }

        @Override
        public int compareTo(Shapes other) {
            return Integer.compare(value, other.value);
        }

        @Override
        protected void finalize() { }

        protected void work() { }

        /** Closes something named, not the object. */
        public void close(String what) { }

        /** Byte Buddy calls this a getter too, so the accessor advice tells the library of it. */
        public int get() {
            return value;
        }

        /** Takes an argument, so it is no getter. */
        public int getAll(int limit) {
            return limit;
        }

        synchronized void shared() { }

        @Override
        public void inherited() { }
    }

    /** Gives {@link Shapes} an interface method to implement. */
    interface Inherits {
        void inherited();
    }

    private static Set<String> marked(Class<?> type) {
        byte[] woven = new ByteBuddy().redefine(type).visit(PooledUseWeaver.of(TelemetryRegistry.class)).make().getBytes();
        Set<String> found = new TreeSet<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc, boolean isInterface) {
                        if (hook.equals("methodEntered")) {
                            found.add(name);
                        }
                    }
                };
            }
        }, 0);
        return found;
    }
}
