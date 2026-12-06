package com.example;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.ignite.*;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.configuration.CacheConfiguration;
import org.apache.ignite.transactions.*;
import org.junit.jupiter.api.*;

/** Interrupt a thread that is BLOCKED inside a call, then check no state leaked (permit, lock, element, tx lock). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BlockedInterruptTest {
    Ignite a, b;
    static final int R = Integer.getInteger("rounds", 30);
    @BeforeAll void up() { a = Node.start("ba"); b = Node.start("bb"); }
    @AfterAll void down() { try { b.close(); } catch (Throwable t) {} try { a.close(); } catch (Throwable t) {} }

    static Thread blocked(Runnable r, AtomicReference<Object> out) throws Exception {
        var started = new CountDownLatch(1);
        var t = new Thread(() -> { started.countDown(); try { r.run(); out.set("returned"); } catch (Throwable e) { out.set(e.getClass().getSimpleName()); } out.compareAndSet(null, "x"); });
        t.start(); started.await(); Thread.sleep(150); return t;
    }

    @Test void semaphorePermit() throws Exception {
        IgniteSemaphore s = a.semaphore("bs", 0, true, true); int lost = 0, acquiredAnyway = 0, flagLost = 0;
        for (int i = 0; i < R; i++) {
            var out = new AtomicReference<Object>(); var fl = new AtomicBoolean();
            var t = blocked(() -> { try { b.semaphore("bs", 0, true, false).acquire(); } catch (Exception e) { fl.set(Thread.currentThread().isInterrupted()); throw e instanceof RuntimeException r ? r : new RuntimeException(e); } }, out);
            t.interrupt(); t.join(10000);
            if ("returned".equals(out.get())) acquiredAnyway++;
            s.release(1);
            boolean got = false; var f = Executors.newSingleThreadExecutor().submit(() -> a.semaphore("bs", 0, true, false).tryAcquire(1, 5, TimeUnit.SECONDS));
            got = f.get(); if (!got) lost++; else if (a.semaphore("bs", 0, true, false).availablePermits() != 0) lost++;
        }
        System.out.println("RESULT blockedSemaphore rounds=" + R + " permitLost=" + lost + " acquireReturnedDespiteInterrupt=" + acquiredAnyway + " final=" + s.availablePermits());
    }

    @Test void lockWaiter() throws Exception {
        IgniteLock l = a.reentrantLock("bl", true, false, true); int stuck = 0, held = 0;
        for (int i = 0; i < R; i++) {
            l.lock(); var out = new AtomicReference<Object>();
            var t = blocked(() -> { var bl = b.reentrantLock("bl", true, false, false); try { bl.lockInterruptibly(); } catch (Exception e) { throw new RuntimeException(e); } }, out);
            t.interrupt(); t.join(10000); if (t.isAlive()) stuck++;
            if ("returned".equals(out.get())) held++;
            l.unlock();
            boolean ok = CompletableFuture.supplyAsync(() -> { var x = a.reentrantLock("bl", true, false, false); try { if (x.tryLock(5, TimeUnit.SECONDS)) { x.unlock(); return true; } } catch (Exception e) { } return false; }).get();
            if (!ok) stuck++;
        }
        System.out.println("RESULT blockedLock rounds=" + R + " lockUnavailableAfter=" + stuck + " waiterAcquiredDespiteInterrupt=" + held + " isLocked=" + l.isLocked());
    }

    @Test void queueTake() throws Exception {
        var q = a.<Integer>queue("bq", 0, new org.apache.ignite.configuration.CollectionConfiguration().setBackups(1)); int lost = 0;
        for (int i = 0; i < R; i++) {
            var out = new AtomicReference<Object>(); var taken = new AtomicReference<Integer>();
            var t = blocked(() -> { try { taken.set(b.<Integer>queue("bq", 0, null).take()); } catch (Exception e) { throw new RuntimeException(e); } }, out);
            t.interrupt(); t.join(10000);
            q.put(i); Thread.sleep(50);
            int size = q.size(); if (taken.get() != null) { if (size != 0) lost--; } else if (size != 1) lost++;
            q.clear();
            if (taken.get() != null) lost += 1000;
        }
        System.out.println("RESULT blockedQueueTake rounds=" + R + " anomalies=" + lost);
    }

    @Test void txLockWaiter() throws Exception {
        IgniteCache<Integer,Integer> c = a.getOrCreateCache(new CacheConfiguration<Integer,Integer>("btx").setAtomicityMode(CacheAtomicityMode.TRANSACTIONAL).setBackups(1)); c.put(1, 0); int stuck = 0, wrongExc = 0; var excs = new java.util.TreeMap<String,Integer>();
        for (int i = 0; i < R; i++) {
            var holder = a.transactions().txStart(TransactionConcurrency.PESSIMISTIC, TransactionIsolation.REPEATABLE_READ);
            c.put(1, 1);
            var out = new AtomicReference<Object>();
            var t = blocked(() -> { var cc = b.<Integer,Integer>cache("btx"); try (Transaction tx = b.transactions().txStart(TransactionConcurrency.PESSIMISTIC, TransactionIsolation.REPEATABLE_READ)) { cc.put(1, 2); tx.commit(); } }, out);
            t.interrupt(); t.join(10000); if (t.isAlive()) stuck++;
            excs.merge(String.valueOf(out.get()), 1, Integer::sum);
            holder.commit(); holder.close();
            var f = CompletableFuture.supplyAsync(() -> { try (Transaction tx = a.transactions().txStart(TransactionConcurrency.PESSIMISTIC, TransactionIsolation.REPEATABLE_READ, 5000, 0)) { c.put(1, 3); tx.commit(); return true; } catch (Throwable e) { return false; } });
            if (!f.get()) stuck++;
        }
        System.out.println("RESULT blockedTx rounds=" + R + " stuckOrLockLeaked=" + stuck + " outcomes=" + excs + " final=" + c.get(1));
    }

    @Test void latchWait() throws Exception {
        int bad = 0;
        for (int i = 0; i < R; i++) {
            var l = a.countDownLatch("bc" + i, 1, false, true); var out = new AtomicReference<Object>();
            var t = blocked(() -> { try { b.countDownLatch("bc" + (0), 1, false, false); b.countDownLatch("bc" + 0, 1, false, false); } catch (Exception e) {} }, out);
            t.join(1000);
            var out2 = new AtomicReference<Object>();
            var w = blocked(() -> { try { l.await(); } catch (Exception e) { throw new RuntimeException(e); } }, out2);
            w.interrupt(); w.join(10000); if (w.isAlive()) bad++;
            l.countDown(); if (l.count() != 0) bad++;
        }
        System.out.println("RESULT blockedLatch rounds=" + R + " bad=" + bad);
    }
}
