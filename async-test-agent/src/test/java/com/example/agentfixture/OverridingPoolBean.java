package com.example.agentfixture;

import com.example.agentfixture.PooledAccessorBean.Conn;
import com.example.unwoven.DelegatingPool;
import com.example.unwoven.commons.pool2.ObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * Pool subclasses that override {@code borrowObject()}, reached through calls typed by the trusted
 * pool class (#2209). The call site cannot tell an override that lends by itself from one that passes
 * the call on; the {@code super} call inside a woven override can.
 */
public final class OverridingPoolBean {

    /** Lends one object to every caller with no lock: nothing orders two borrowers. */
    private static final class LendingByItself extends GenericObjectPool<Conn> {
        private final Conn shared = new Conn();

        @Override
        public Conn borrowObject() {
            return shared;
        }
    }

    /** Passes the call on, as a pool that counts or times its borrows does. */
    private static final class PassingOn extends GenericObjectPool<Conn> {
        @Override
        public Conn borrowObject() {
            return super.borrowObject();
        }
    }

    /** Borrows through the timed form it inherits, by a call on itself rather than on super. */
    private static final class PassingOnToItself extends GenericObjectPool<Conn> {
        @Override
        public Conn borrowObject() {
            return borrowObject(5L);
        }
    }

    /** Passes the call on to an override the agent does not weave, whose own super call is not seen. */
    private static final class AboveAnUnwovenOverride extends DelegatingPool<Conn> {
        @Override
        public Conn borrowObject() {
            return super.borrowObject();
        }
    }

    private final GenericObjectPool<Conn> lendingByItself = new LendingByItself();
    private final GenericObjectPool<Conn> passingOn = with(new PassingOn());
    private final GenericObjectPool<Conn> passingOnToItself = with(new PassingOnToItself());
    private final GenericObjectPool<Conn> aboveAnUnwovenOverride = with(new AboveAnUnwovenOverride());
    private final GenericObjectPool<Conn> unwovenOverride = with(new DelegatingPool<>());
    private final ObjectPool<Conn> passingOnThroughInterface = with(new PassingOn());
    private final ObjectPool<Conn> passingOnToItselfThroughInterface = with(new PassingOnToItself());

    private static GenericObjectPool<Conn> with(GenericObjectPool<Conn> pool) {
        pool.addObject(new Conn());
        return pool;
    }

    /** Borrows, uses and returns through the pool whose override lends by itself. */
    public void useLendingByItself() {
        Conn conn = lendingByItself.borrowObject();
        PooledAccessorBean.use(conn);
        lendingByItself.returnObject(conn);
    }

    /** Borrows, uses and returns through the override that passes the call on. */
    public void usePassingOn() {
        Conn conn = passingOn.borrowObject();
        PooledAccessorBean.use(conn);
        passingOn.returnObject(conn);
    }

    /** Borrows, uses and returns through the override that calls another borrow form on itself. */
    public void usePassingOnToItself() {
        Conn conn = passingOnToItself.borrowObject();
        PooledAccessorBean.use(conn);
        passingOnToItself.returnObject(conn);
    }

    /** Borrows, uses and returns through a woven override above an unwoven one. */
    public void useAboveAnUnwovenOverride() {
        Conn conn = aboveAnUnwovenOverride.borrowObject();
        PooledAccessorBean.use(conn);
        aboveAnUnwovenOverride.returnObject(conn);
    }

    /** Borrows, uses and returns through an override the agent does not weave. */
    public void useUnwovenOverride() {
        Conn conn = unwovenOverride.borrowObject();
        PooledAccessorBean.use(conn);
        unwovenOverride.returnObject(conn);
    }

    /** Borrows, uses and returns through the interface, from each override that passes the call on. */
    public void usePassingOnThroughInterface() {
        Conn conn = passingOnThroughInterface.borrowObject();
        PooledAccessorBean.use(conn);
        passingOnThroughInterface.returnObject(conn);
        Conn other = passingOnToItselfThroughInterface.borrowObject();
        PooledAccessorBean.use(other);
        passingOnToItselfThroughInterface.returnObject(other);
    }
}
