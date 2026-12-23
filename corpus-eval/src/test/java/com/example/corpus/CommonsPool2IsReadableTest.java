package com.example.corpus;

import org.apache.commons.pool2.BaseKeyedPooledObjectFactory;
import org.apache.commons.pool2.BasePooledObjectFactory;
import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.impl.DefaultPooledObject;
import org.apache.commons.pool2.impl.GenericKeyedObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.SoftReferenceObjectPool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.HappensBefore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The library asks a commons-pool2 pool whether an object is back through private names
 * ({@code allObjects}, {@code poolMap}, {@code allReferences} and the wrapper's {@code state}) and counts
 * its loans through {@code getBorrowedCount()}. Its own tests use stand-ins that carry the same names, so
 * a release that renames one would silence the agent's {@code POOLED_OBJECT_USE_AFTER_RETURN} feed with
 * every test green (#2212). These are the real pools, at the version in {@code versions/pom.xml}.
 *
 * <p>The answer that counts is the "no" after a return: a pool that cannot be read is taken to have the
 * object on loan.
 */
class CommonsPool2IsReadableTest {

    private static final class Conn {
    }

    private static final class ConnFactory extends BasePooledObjectFactory<Conn> {
        @Override
        public Conn create() {
            return new Conn();
        }

        @Override
        public PooledObject<Conn> wrap(Conn conn) {
            return new DefaultPooledObject<>(conn);
        }
    }

    private static final class KeyedConnFactory extends BaseKeyedPooledObjectFactory<String, Conn> {
        @Override
        public Conn create(String key) {
            return new Conn();
        }

        @Override
        public PooledObject<Conn> wrap(Conn conn) {
            return new DefaultPooledObject<>(conn);
        }
    }

    @Test
    @DisplayName("GenericObjectPool says what it has on loan and how many loans it made")
    void theGenericPool() throws Exception {
        try (var pool = new GenericObjectPool<>(new ConnFactory())) {
            assertEquals(0, HappensBefore.loansMade(pool));
            Conn conn = pool.borrowObject();
            assertEquals(1, HappensBefore.loansMade(pool));
            assertTrue(HappensBefore.mayHaveLent(pool, conn, 0), "on loan");
            assertFalse(HappensBefore.mayHaveLent(pool, conn, 1), "no loan since");
            pool.returnObject(conn);
            assertFalse(HappensBefore.mayHaveLent(pool, conn, 0), "lent, and back; true also when the pool cannot be read");
        }
    }

    @Test
    @DisplayName("GenericKeyedObjectPool says what it has on loan and how many loans it made")
    void theKeyedPool() throws Exception {
        try (var pool = new GenericKeyedObjectPool<>(new KeyedConnFactory())) {
            assertEquals(0, HappensBefore.loansMade(pool));
            Conn conn = pool.borrowObject("a");
            assertEquals(1, HappensBefore.loansMade(pool));
            assertTrue(HappensBefore.mayHaveLent(pool, conn, 0), "on loan");
            assertFalse(HappensBefore.mayHaveLent(pool, conn, 1), "no loan since");
            pool.returnObject("a", conn);
            assertFalse(HappensBefore.mayHaveLent(pool, conn, 0), "lent, and back; true also when the pool cannot be read");
        }
    }

    @Test
    @DisplayName("SoftReferenceObjectPool says what it has on loan, and counts no loans")
    void theSoftReferencePool() throws Exception {
        try (var pool = new SoftReferenceObjectPool<>(new ConnFactory())) {
            Conn conn = pool.borrowObject();
            assertEquals(-1, HappensBefore.loansMade(pool), "it keeps no count");
            assertTrue(HappensBefore.mayHaveLent(pool, conn, -1), "on loan");
            pool.returnObject(conn);
            assertFalse(HappensBefore.mayHaveLent(pool, conn, -1), "back; true also when the pool cannot be read");
        }
    }
}
