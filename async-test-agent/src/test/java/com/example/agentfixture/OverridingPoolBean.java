package com.example.agentfixture;

import com.example.agentfixture.PooledAccessorBean.Conn;
import com.example.unwoven.DelegatingPool;
import com.example.unwoven.PoolTimer;
import com.example.unwoven.TimedDelegatingPool;
import com.example.unwoven.commons.pool2.ObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

import java.util.function.Supplier;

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

    /** Hands the object of its one real loan to every caller, so the pool has it on loan to all of them (#2217 review). */
    private static final class SharingOneLoan extends GenericObjectPool<Conn> {
        private Conn current;

        @Override
        public Conn borrowObject() {
            if (current == null) {
                current = super.borrowObject();
            }
            return current;
        }

        @Override
        public void returnObject(Conn conn) {
            // kept for the next caller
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

    /** Passes the call on from a lambda, so its {@code super} call is in a synthetic method. */
    private static final class PassingOnInALambda extends GenericObjectPool<Conn> {
        @Override
        public Conn borrowObject() {
            return timed(() -> super.borrowObject());
        }
    }

    /** Passes the call on through a borrow form that only a class the agent does not weave overrides. */
    private static final class PassingOnThroughAnotherForm extends TimedDelegatingPool<Conn> {
        @Override
        public Conn borrowObject() {
            return borrowObject(java.time.Duration.ofMillis(5));
        }
    }

    /** Passes the call on through a helper the agent does not weave, so no borrow is seen inside it (#2217). */
    private static final class PassingOnThroughAHelper extends GenericObjectPool<Conn> {
        @Override
        public Conn borrowObject() {
            return PoolTimer.borrow(this);
        }
    }

    /** Passes the call on to another pool by method reference, which is no call site to weave. */
    private static final class PassingOnByReference extends GenericObjectPool<Conn> {
        private final GenericObjectPool<Conn> other = new GenericObjectPool<>();

        @Override
        public void addObject(Conn conn) {
            other.addObject(conn);
        }

        @Override
        public Conn borrowObject() {
            return timed(other::borrowObject);
        }

        @Override
        public void returnObject(Conn conn) {
            other.returnObject(conn);
        }
    }

    private static Conn timed(Supplier<Conn> borrow) {
        return borrow.get();
    }

    private final GenericObjectPool<Conn> passingOnInALambda = with(new PassingOnInALambda());
    private final GenericObjectPool<Conn> passingOnThroughAnotherForm = with(new PassingOnThroughAnotherForm());
    private final GenericObjectPool<Conn> passingOnThroughAHelper = with(new PassingOnThroughAHelper());
    private final GenericObjectPool<Conn> passingOnByReference = with(new PassingOnByReference());
    private final GenericObjectPool<Conn> lendingByItself = new LendingByItself();
    private final GenericObjectPool<Conn> sharingOneLoan = with(new SharingOneLoan());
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

    /** Borrows, uses and returns through the override that shares the object of one loan. */
    public void useSharingOneLoan() {
        Conn conn = sharingOneLoan.borrowObject();
        PooledAccessorBean.use(conn);
        sharingOneLoan.returnObject(conn);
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

    /** Borrows, uses and returns through the override whose {@code super} call is in a lambda. */
    public void usePassingOnInALambda() {
        Conn conn = passingOnInALambda.borrowObject();
        PooledAccessorBean.use(conn);
        passingOnInALambda.returnObject(conn);
    }

    /** Borrows, uses and returns through the override that passes on to a form an unwoven class overrides. */
    public void usePassingOnThroughAnotherForm() {
        Conn conn = passingOnThroughAnotherForm.borrowObject();
        PooledAccessorBean.use(conn);
        passingOnThroughAnotherForm.returnObject(conn);
    }

    /** Borrows, uses and returns through the override whose borrow is made by an unwoven helper. */
    public void usePassingOnThroughAHelper() {
        Conn conn = passingOnThroughAHelper.borrowObject();
        PooledAccessorBean.use(conn);
        passingOnThroughAHelper.returnObject(conn);
    }

    /** Borrows, uses and returns through the override that borrows from another pool by method reference. */
    public void usePassingOnByReference() {
        Conn conn = passingOnByReference.borrowObject();
        PooledAccessorBean.use(conn);
        passingOnByReference.returnObject(conn);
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
