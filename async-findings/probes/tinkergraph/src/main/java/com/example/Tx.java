package com.example;

import org.apache.tinkerpop.gremlin.structure.util.TransactionException;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/** One transaction of a TinkerTransactionGraph on the calling thread. */
public final class Tx {
    public interface Work {
        void run() throws Exception;
    }

    private Tx() {
    }

    /** True if the transaction committed, false if it ended in the conflict that the graph documents (rolled back). */
    public static boolean commit(TinkerTransactionGraph g, Work work) throws Exception {
        try {
            work.run();
            g.tx().commit();
            return true;
        } catch (TransactionException conflict) {
            rollback(g);
            return false;
        } catch (Exception e) {
            rollback(g);
            throw e;
        }
    }

    public static void rollback(TinkerTransactionGraph g) {
        if (g.tx().isOpen()) g.tx().rollback();
    }
}
