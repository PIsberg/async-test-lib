package com.example;

import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.jgit.lib.*;

/**
 * Direct statement of the defect, without walking history: how often do two compare-and-swap
 * updates that both name the same expected old value both report success?
 */
public final class CasPairs {
    public static void main(String[] args) throws Exception {
        for (int run = 0; run < 3; run++) {
            for (boolean reftable : new boolean[] {false, true}) {
                for (int writers : new int[] {1, 2, 8}) {
                    for (boolean shared : new boolean[] {true, false}) {
                        once(reftable, shared, writers, 200);
                    }
                }
            }
        }
    }

    static void once(boolean reftable, boolean shared, int writers, int attempts) throws Exception {
        File dir = Repos.create(reftable);
        ObjectId base;
        try (Repository r = Repos.open(dir)) {
            base = Repos.commit(r, null, "base");
            RefUpdate u = r.updateRef(Plain.MAIN);
            u.setNewObjectId(base);
            u.update();
        }
        Map<ObjectId, Integer> winnersPerOld = new ConcurrentHashMap<>();
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        try (Repository common = Repos.open(dir)) {
            Plain.run(writers, () -> {
                Repository r = shared ? common : Repos.open(dir);
                for (int i = 0; i < attempts; i++) {
                    try {
                        ObjectId old = r.exactRef(Plain.MAIN).getObjectId().copy();
                        ObjectId next = Repos.commit(r, old, Thread.currentThread().getName() + "-" + i);
                        RefUpdate u = r.updateRef(Plain.MAIN);
                        u.setExpectedOldObjectId(old);
                        u.setNewObjectId(next);
                        RefUpdate.Result res = u.update();
                        if (res == RefUpdate.Result.FAST_FORWARD) {
                            ok.incrementAndGet();
                            winnersPerOld.merge(old, 1, Integer::sum);
                        }
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    }
                }
                if (!shared) {
                    r.close();
                }
                return null;
            });
        }
        try (Repository r = Repos.open(dir)) {
            long doubled = winnersPerOld.values().stream().filter(n -> n > 1).count();
            int commits = Repos.chainLength(r, Plain.MAIN) - 1;
            System.out.println((reftable ? "reftable" : "files   ") + " writers=" + writers + " shared=" + shared
                    + " successes=" + ok + " oldValuesWonTwiceOrMore=" + doubled + " commitsInHistory=" + commits
                    + " lost=" + (ok.get() - commits) + " exceptions=" + errors);
        }
    }
}
