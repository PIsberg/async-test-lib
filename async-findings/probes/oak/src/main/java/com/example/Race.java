package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.jcr.*;
import javax.jcr.lock.LockException;
import javax.jcr.lock.LockManager;

/**
 * No async-test-lib. Each round, THREADS sessions of one user try the same thing at the same moment, and we
 * count how many were told they succeeded. Arguments: stores. -Donly=regex picks scenarios.
 */
public final class Race {
    static final int THREADS = Integer.getInteger("threads", 4);
    static final int ROUNDS = Integer.getInteger("rounds", 200);

    interface Attempt {
        /** @return true when this session was told it won */
        boolean run(Session s, int round, int me) throws Exception;
    }

    interface Setup {
        void run(Session s, int round) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        for (String store : args.length > 0 ? args : new String[] {"memory", "segment"}) {
            // JCR lock: only one lock() on an unlocked node may succeed
            race(store, "openScopedLock", (s, r) -> lockable(s, r), (s, r, me) -> {
                s.getWorkspace().getLockManager().lock("/l" + r, false, false, 600, "owner");
                return true;
            });
            race(store, "sessionScopedLock", (s, r) -> lockable(s, r), (s, r, me) -> {
                s.getWorkspace().getLockManager().lock("/l" + r, false, true, 600, "owner");
                return true;
            });
            race(store, "lockWithOwnOwnerInfo", (s, r) -> lockable(s, r), (s, r, me) -> {
                s.getWorkspace().getLockManager().lock("/l" + r, false, false, 600, "owner" + me);
                return true;
            });
            // claim by creating a node that must not exist
            race(store, "addNodeSameContent", (s, r) -> {
            }, (s, r, me) -> {
                if (s.nodeExists("/c" + r)) return false;
                s.getRootNode().addNode("c" + r, "nt:unstructured");
                s.save();
                return true;
            });
            race(store, "addNodeOwnContent", (s, r) -> {
            }, (s, r, me) -> {
                if (s.nodeExists("/d" + r)) return false;
                s.getRootNode().addNode("d" + r, "nt:unstructured").setProperty("by", me);
                s.save();
                return true;
            });
            // delete is a claim too: take a work item
            race(store, "removeNode", (s, r) -> {
                s.getRootNode().addNode("q" + r, "nt:unstructured");
                s.save();
            }, (s, r, me) -> {
                if (!s.nodeExists("/q" + r)) return false;
                s.getNode("/q" + r).remove();
                s.save();
                return true;
            });
            // compare and set on a property
            race(store, "setPropertySameValue", (s, r) -> {
                s.getRootNode().addNode("p" + r, "nt:unstructured").setProperty("state", "free");
                s.save();
            }, (s, r, me) -> {
                Node n = s.getNode("/p" + r);
                if (!n.getProperty("state").getString().equals("free")) return false;
                n.setProperty("state", "taken");
                s.save();
                return true;
            });
        }
        System.exit(0);
    }

    static void lockable(Session s, int r) throws Exception {
        s.getRootNode().addNode("l" + r, "nt:unstructured").addMixin("mix:lockable");
        s.save();
    }

    static void race(String store, String name, Setup setup, Attempt attempt) throws Exception {
        if (!name.matches(".*" + System.getProperty("only", "") + ".*")) return;
        long start = System.currentTimeMillis();
        try (Repo repo = new Repo(store)) {
            Session admin = repo.login();
            AtomicInteger[] won = new AtomicInteger[ROUNDS];
            for (int r = 0; r < ROUNDS; r++) {
                won[r] = new AtomicInteger();
                setup.run(admin, r);
            }
            Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
            CyclicBarrier together = new CyclicBarrier(THREADS);
            ExecutorService pool = Executors.newFixedThreadPool(THREADS);
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                int me = t;
                fs.add(pool.submit(() -> {
                    Session s = repo.login();
                    for (int r = 0; r < ROUNDS; r++) {
                        s.refresh(false);
                        together.await(60, TimeUnit.SECONDS);
                        try {
                            if (attempt.run(s, r, me)) won[r].incrementAndGet();
                        } catch (RepositoryException e) {
                            reasons.computeIfAbsent(e.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
                            s.refresh(false);
                        }
                    }
                    s.logout();
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get(300, TimeUnit.SECONDS);
            pool.shutdown();
            int several = 0, none = 0, most = 0;
            for (AtomicInteger w : won) {
                if (w.get() > 1) several++;
                if (w.get() == 0) none++;
                most = Math.max(most, w.get());
            }
            System.out.println("RESULT " + store + " " + name + ": rounds=" + ROUNDS + " with more than one winner=" + several
                    + " (most " + most + ") with none=" + none + " refused=" + reasons + " " + (System.currentTimeMillis() - start) + "ms");
            admin.logout();
        } catch (Throwable e) {
            System.out.println("RESULT " + store + " " + name + ": FAILED " + e);
            e.printStackTrace();
        }
    }
}
