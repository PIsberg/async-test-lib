package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every {@code borrowObject} form {@link PoolHandOffWeaver#isPoolCall} recognises has a copy of the
 * pool to put under it (#2058). The two are kept in step by hand; a form added to one alone would
 * weave a stack the verifier rejects, which leaves a retransformed class unwoven with no finding.
 */
class PoolHandOffWeaverTest {

    private static final String POOL = "org/apache/commons/pool2/impl/GenericObjectPool";

    private static final String KEYED = "org/apache/commons/pool2/impl/GenericKeyedObjectPool";

    /** The factory callbacks a borrow runs, and where each keeps its {@code PooledObject} (#2208). */
    @Test
    void theBorrowSideFactoryCallbacksAreRecognisedByTheirWrapper() {
        String wrapper = "Lorg/apache/commons/pool2/PooledObject;";
        assertEquals(1, PoolHandOffWeaver.callbackWrapper("activateObject", "(" + wrapper + ")V"));
        assertEquals(1, PoolHandOffWeaver.callbackWrapper("validateObject", "(" + wrapper + ")Z"));
        assertEquals(2, PoolHandOffWeaver.callbackWrapper("activateObject", "(Ljava/lang/Object;" + wrapper + ")V"));
        assertEquals(2, PoolHandOffWeaver.callbackWrapper("validateObject", "([B" + wrapper + ")Z"));
        assertEquals(1, PoolHandOffWeaver.callbackWrapper("activateObject",
                "(Lorg/apache/tomcat/dbcp/pool2/PooledObject;)V"), "Tomcat's repackaged copy");

        assertEquals(-1, PoolHandOffWeaver.callbackWrapper("passivateObject", "(" + wrapper + ")V"),
                "runs on the returning thread");
        assertEquals(-1, PoolHandOffWeaver.callbackWrapper("activateObject", "(Ljava/lang/Object;)V"),
                "commons-pool 1.x hands over the object itself");
        assertEquals(-1, PoolHandOffWeaver.callbackWrapper("activateObject", "(J" + wrapper + ")V"),
                "a primitive first argument is no key");
        assertEquals(-1, PoolHandOffWeaver.callbackWrapper("activateObject", "()V"));
    }

    /**
     * The hook's INVOKESTATIC is the last instruction before the {@code returnObject} call, in
     * every return form and both hook flavours: {@code AgentPoolHooks} finds the pool call at the
     * hook's bytecode index plus 3 (#2141), and anything inserted after the hook would make every
     * factory callback's write read as a race again.
     */
    @Test
    void theOfferHookIsTheLastInstructionBeforeTheReturn() {
        for (String descriptor : List.of("(Ljava/lang/Object;)V", "(Ljava/lang/Object;Ljava/lang/Object;)V")) {
            for (boolean confirm : new boolean[] {false, true}) {
                List<String> emitted = new java.util.ArrayList<>();
                PoolHandOffWeaver.offerReturned(new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(int opcode) {
                        emitted.add("insn " + opcode);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                        emitted.add((opcode == Opcodes.INVOKESTATIC ? "invokestatic " : "call ") + owner + "." + name);
                    }
                }, descriptor, confirm);
                assertTrue(emitted.get(emitted.size() - 1).equals("invokestatic se/deversity/asynctest/telemetry/TelemetryRegistry."
                                + (confirm ? "ownershipOfferedToPool" : "ownershipOffered")),
                        descriptor + " confirm=" + confirm + " must end on the hook's INVOKESTATIC: " + emitted);
            }
        }
    }

    @Test
    void everyRecognisedKeyedBorrowAndReturnHasACopy() {
        for (String descriptor : List.of("(Ljava/lang/Object;)Ljava/lang/Object;",
                "(Ljava/lang/Object;Ljava/time/Duration;)Ljava/lang/Object;", "(Ljava/lang/Object;J)Ljava/lang/Object;")) {
            assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, KEYED, "borrowObject", descriptor, false),
                    descriptor + " is a keyed borrow (#2121)");
            assertDoesNotThrow(() -> PoolHandOffWeaver.copyPoolUnderBorrowArguments(
                    new MethodVisitor(Opcodes.ASM9) { }, descriptor), descriptor);
        }
        String keyedReturn = "(Ljava/lang/Object;Ljava/lang/Object;)V";
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, KEYED, "returnObject", keyedReturn, true));
        assertDoesNotThrow(() -> PoolHandOffWeaver.offerReturned(new MethodVisitor(Opcodes.ASM9) { }, keyedReturn));
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, KEYED, "borrowObject", "()Ljava/lang/Object;",
                false), "a keyed pool has no unkeyed borrow");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, POOL, "returnObject", keyedReturn, true),
                "an unkeyed pool has no keyed return");
    }

    @Test
    void everyRecognisedBorrowHasACopyUnderItsArguments() {
        for (String descriptor : List.of("()Ljava/lang/Object;", "(Ljava/time/Duration;)Ljava/lang/Object;",
                "(J)Ljava/lang/Object;")) {
            assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, POOL, "borrowObject", descriptor, false),
                    descriptor + " is a borrow");
            assertDoesNotThrow(() -> PoolHandOffWeaver.copyPoolUnderBorrowArguments(
                    new MethodVisitor(Opcodes.ASM9) { }, descriptor), descriptor);
        }
    }

    @Test
    void aSubclassOwnerIsResolvedThroughTheTypePool() {
        net.bytebuddy.pool.TypePool pool = net.bytebuddy.pool.TypePool.Default.ofSystemLoader();
        String borrow = "()Ljava/lang/Object;";
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/unwoven/SubclassedPool",
                "borrowObject", borrow, false, pool), "one level below the pool");
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/unwoven/SubSubclassedPool",
                "returnObject", "(Ljava/lang/Object;)V", true, pool), "two levels below the pool");
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/unwoven/KeyedSubclassedPool",
                "borrowObject", "(Ljava/lang/Object;J)Ljava/lang/Object;", false, pool), "a keyed subclass");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/unwoven/SharingPool",
                "borrowObject", borrow, false, pool), "an override may lend without the pool's lock");
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/unwoven/SharingPool",
                "returnObject", "(Ljava/lang/Object;)V", true, pool), "a method it does not override is the pool's");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/Missing",
                "borrowObject", borrow, false, pool), "an owner the pool cannot read is no pool, and nothing throws");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/unwoven/SubclassedPool",
                "borrowObject", borrow, false, null), "without a type pool only the name counts");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL,
                "org/apache/commons/pool2/impl/SoftReferenceObjectPool", "borrowObject", "(J)Ljava/lang/Object;",
                false), "the soft reference pool declares no timed borrow");
    }

    @Test
    void aBorrowFormWithNoCopyIsRefusedRatherThanWovenWrong() {
        String unknown = "(Ljava/lang/String;I)Ljava/lang/Object;";
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, POOL, "borrowObject", unknown, false),
                "a borrow form the pool does not declare is not recognised");
        assertThrows(IllegalArgumentException.class, () -> PoolHandOffWeaver.copyPoolUnderBorrowArguments(
                new MethodVisitor(Opcodes.ASM9) { }, unknown));
        assertThrows(IllegalArgumentException.class, () -> PoolHandOffWeaver.offerReturned(
                new MethodVisitor(Opcodes.ASM9) { }, unknown));
    }

    @Test
    void interfaceAndBaseClassCallsAreRecognisedAndConfirmedAtRun() {
        String api = "org/apache/commons/pool2/";
        String borrow = "()Ljava/lang/Object;";
        String giveBack = "(Ljava/lang/Object;)V";
        String keyedBorrow = "(Ljava/lang/Object;)Ljava/lang/Object;";
        String keyedReturn = "(Ljava/lang/Object;Ljava/lang/Object;)V";
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, api + "ObjectPool", "borrowObject", borrow, false));
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, api + "ObjectPool", "returnObject", giveBack, true));
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, api + "KeyedObjectPool", "borrowObject",
                keyedBorrow, false));
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, api + "KeyedObjectPool", "returnObject",
                keyedReturn, true));
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, api + "BaseObjectPool", "borrowObject", borrow, false));
        for (String type : List.of("ObjectPool", "KeyedObjectPool", "BaseObjectPool")) {
            assertTrue(PoolHandOffWeaver.confirmsAtRun(api + type, "borrowObject", borrow, null),
                    type + " may reach any implementation");
        }
        assertTrue(!PoolHandOffWeaver.confirmsAtRun(POOL, "borrowObject", borrow, null),
                "the concrete pool is trusted by its name, as before");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, api + "ObjectPool", "borrowObject", borrow, false),
                "an interface is never the owner of an INVOKEVIRTUAL");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, POOL, "borrowObject", borrow, false),
                "nor a class the owner of an INVOKEINTERFACE");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, api + "ObjectPool", "borrowObject",
                "(Ljava/time/Duration;)Ljava/lang/Object;", false), "the interface declares no timed borrow");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, api + "KeyedObjectPool", "returnObject",
                giveBack, true), "a keyed return takes the key");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, "com/example/MyObjectPool", "borrowObject",
                borrow, false), "a name that only ends like the interface is no pool");
    }

    @Test
    void tomcatsRepackagedPoolsAreRecognised() {
        String tomcat = "org/apache/tomcat/dbcp/pool2/impl/";
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, tomcat + "GenericObjectPool", "borrowObject",
                "()Ljava/lang/Object;", false), "Tomcat's DBCP copy of the generic pool (#2140)");
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, tomcat + "GenericKeyedObjectPool", "returnObject",
                "(Ljava/lang/Object;Ljava/lang/Object;)V", true), "and of the keyed pool");
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, tomcat + "SoftReferenceObjectPool", "returnObject",
                "(Ljava/lang/Object;)V", true), "and of the soft reference pool");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "com/example/MyGenericObjectPool", "borrowObject",
                "()Ljava/lang/Object;", false), "a name that only ends like the class is no pool");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "x/mypool2/impl/GenericObjectPool", "borrowObject",
                "()Ljava/lang/Object;", false), "the tail starts at a package boundary");
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, "org/apache/commons/pool/impl/GenericObjectPool",
                "borrowObject", "()Ljava/lang/Object;", false), "commons-pool 1.x is another pool");
        assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEINTERFACE, "org/apache/tomcat/dbcp/pool2/ObjectPool",
                "borrowObject", "()Ljava/lang/Object;", false), "Tomcat's DataSource calls through the interface (#2121)");
        assertTrue(PoolHandOffWeaver.confirmsAtRun("org/apache/tomcat/dbcp/pool2/ObjectPool", "borrowObject",
                "()Ljava/lang/Object;", null), "which may reach any implementation, so the hook confirms the pool");
    }
}
