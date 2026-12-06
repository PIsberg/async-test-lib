package com.example;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.ignite.*;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.configuration.CacheConfiguration;
import org.apache.ignite.transactions.*;
import org.junit.jupiter.api.*;

/** A transaction waiting for a key lock held by another transaction: does an interrupt end the wait? */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TxWaitInterruptTest {
    Ignite a, b;
    @BeforeAll void up() { a = Node.start("ta"); b = Node.start("tb"); }
    @AfterAll void down() { try { b.close(); } catch (Throwable t) {} try { a.close(); } catch (Throwable t) {} }

    @Test void interruptTxLockWaiter() throws Exception {
        for (var cfg : new Object[][]{{TransactionConcurrency.PESSIMISTIC, "put"}, {TransactionConcurrency.PESSIMISTIC, "get"}, {TransactionConcurrency.OPTIMISTIC, "commit"}}) {
            var conc = (TransactionConcurrency) cfg[0]; var op = (String) cfg[1];
            IgniteCache<Integer,Integer> c = a.getOrCreateCache(new CacheConfiguration<Integer,Integer>("w" + conc + op).setAtomicityMode(CacheAtomicityMode.TRANSACTIONAL).setBackups(1)); c.put(1, 0);
            Ignite waiterNode = a; // same node: no network involved
            for (int round = 0; round < 3; round++) {
                var holder = a.transactions().txStart(TransactionConcurrency.PESSIMISTIC, TransactionIsolation.REPEATABLE_READ); c.put(1, 1);
                var result = new AtomicReference<String>(); var flag = new AtomicBoolean(); var stack = new AtomicReference<String>(); var th = new AtomicReference<Thread>();
                var cc = waiterNode.<Integer,Integer>cache("w" + conc + op);
                var t = new Thread(() -> { try (Transaction tx = waiterNode.transactions().txStart(conc, TransactionIsolation.REPEATABLE_READ)) {
                        if (op.equals("get")) cc.get(1); else cc.put(1, 2);
                        tx.commit(); result.set("committed"); } catch (Throwable e) { result.set(e.getClass().getSimpleName() + "<-" + (e.getCause() == null ? "" : e.getCause().getClass().getSimpleName())); } flag.set(Thread.currentThread().isInterrupted()); });
                t.start(); Thread.sleep(500); t.interrupt(); t.join(3000);
                boolean aliveAfterInterrupt = t.isAlive();
                if (aliveAfterInterrupt) { var sb = new StringBuilder(); for (var e : t.getStackTrace()) sb.append(e).append('|'); stack.set(sb.substring(0, Math.min(400, sb.length()))); }
                long t0 = System.currentTimeMillis(); holder.commit(); holder.close(); t.join(30000);
                System.out.println("RESULT txwait " + conc + " " + op + " round=" + round + " aliveAfterInterrupt3s=" + aliveAfterInterrupt + " result=" + result + " flagAtEnd=" + flag + " endedMsAfterRelease=" + (System.currentTimeMillis() - t0) + " stack=" + stack.get());
            }
        }
    }
}
