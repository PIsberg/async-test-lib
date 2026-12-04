package com.example;

import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.lib.*;

/** The same defect through the other conditional ref operations, 200 rounds of 4 racing threads each. */
public final class More {
    static final int ROUNDS = 200;
    static final int THREADS = 4;

    public static void main(String[] args) throws Exception {
        for (boolean reftable : new boolean[] {false, true}) {
            for (String op : new String[] {"fastForwardOnly", "createIfAbsent", "deleteIfUnchanged", "porcelainTag", "porcelainBranch", "externallyLocked"}) {
                once(reftable, op);
            }
        }
    }

    static void once(boolean reftable, String op) throws Exception {
        File dir = Repos.create(reftable);
        int roundsWithTwoWinners = 0;
        int winners = 0;
        Map<String, Integer> other = new ConcurrentSkipListMap<>();
        Object external = new Object();
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try (Repository r = Repos.open(dir)) {
            ObjectId base = Repos.commit(r, null, "base");
            set(r, Plain.MAIN, base);
            for (int round = 0; round < ROUNDS; round++) {
                String name = "refs/heads/n" + round;
                ObjectId tip = r.exactRef(Plain.MAIN).getObjectId().copy();
                if (op.equals("deleteIfUnchanged")) {
                    set(r, name, tip);
                }
                ObjectId[] next = new ObjectId[THREADS];
                for (int i = 0; i < THREADS; i++) {
                    next[i] = Repos.commit(r, tip, round + "-" + i);
                }
                CyclicBarrier start = new CyclicBarrier(THREADS);
                AtomicInteger won = new AtomicInteger();
                List<Future<?>> fs = new ArrayList<>();
                for (int i = 0; i < THREADS; i++) {
                    int me = i;
                    int n = round;
                    fs.add(pool.submit(() -> {
                        start.await();
                        try {
                            switch (op) {
                                case "fastForwardOnly" -> {
                                    // No expected value, no force: only a descendant of the current tip may be accepted.
                                    RefUpdate u = r.updateRef(Plain.MAIN);
                                    u.setNewObjectId(next[me]);
                                    if (u.update() == RefUpdate.Result.FAST_FORWARD) won.incrementAndGet();
                                }
                                case "createIfAbsent" -> {
                                    RefUpdate u = r.updateRef(name);
                                    u.setExpectedOldObjectId(ObjectId.zeroId());
                                    u.setNewObjectId(next[me]);
                                    if (u.update() == RefUpdate.Result.NEW) won.incrementAndGet();
                                }
                                case "deleteIfUnchanged" -> {
                                    // One thread moves the branch, the others delete it only if it has not moved.
                                    RefUpdate u = r.updateRef(name);
                                    u.setExpectedOldObjectId(tip);
                                    if (me == 0) {
                                        u.setNewObjectId(next[me]);
                                        if (u.update() == RefUpdate.Result.FAST_FORWARD) won.incrementAndGet();
                                    } else if (me == 1) {
                                        u.setForceUpdate(true);
                                        if (u.delete() == RefUpdate.Result.FORCED) won.incrementAndGet();
                                    }
                                }
                                case "porcelainTag" -> {
                                    try (Git git = new Git(r); var walk = new org.eclipse.jgit.revwalk.RevWalk(r)) {
                                        git.tag().setName("t" + n).setObjectId(walk.parseCommit(next[me])).setAnnotated(false).call();
                                        won.incrementAndGet();
                                    }
                                }
                                case "porcelainBranch" -> {
                                    try (Git git = new Git(r)) {
                                        git.branchCreate().setName("b" + n).setStartPoint(next[me].name()).call();
                                        won.incrementAndGet();
                                    }
                                }
                                case "externallyLocked" -> {
                                    synchronized (external) {
                                        RefUpdate u = r.updateRef(Plain.MAIN);
                                        u.setExpectedOldObjectId(tip);
                                        u.setNewObjectId(next[me]);
                                        if (u.update() == RefUpdate.Result.FAST_FORWARD) won.incrementAndGet();
                                    }
                                }
                                default -> throw new IllegalStateException(op);
                            }
                        } catch (Exception e) {
                            other.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
                winners += won.get();
                if (won.get() > 1) roundsWithTwoWinners++;
            }
        }
        pool.shutdown();
        System.out.println((reftable ? "reftable " : "files    ") + op + ": rounds=" + ROUNDS + " successes=" + winners
                + " roundsWithMoreThanOneWinner=" + roundsWithTwoWinners + " " + other);
    }

    static void set(Repository r, String name, ObjectId id) throws Exception {
        RefUpdate u = r.updateRef(name);
        u.setNewObjectId(id);
        u.update();
    }
}
