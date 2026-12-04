package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** One reftable Repository shared by every thread, each adding a commit by compare-and-swap. */
class ReftableCasProbeTest {
    static Repository repo;
    static final AtomicInteger successes = new AtomicInteger();

    @BeforeAll
    static void open() throws Exception {
        File dir = Repos.create(true);
        repo = Repos.open(dir);
        RefUpdate u = repo.updateRef(Plain.MAIN);
        u.setNewObjectId(Repos.commit(repo, null, "base"));
        u.update();
    }

    @AsyncTest(threads = 4, invocations = 50, timeoutMs = 300_000)
    void commitByCompareAndSwap() throws Exception {
        ObjectId old = repo.exactRef(Plain.MAIN).getObjectId().copy();
        ObjectId next = Repos.commit(repo, old, Thread.currentThread().getName() + " " + System.nanoTime());
        RefUpdate u = repo.updateRef(Plain.MAIN);
        u.setExpectedOldObjectId(old);
        u.setNewObjectId(next);
        if (u.update() == RefUpdate.Result.FAST_FORWARD) {
            successes.incrementAndGet();
        }
    }

    @AfterAll
    static void everySuccessIsInHistory() throws Exception {
        try (Repository r = repo) {
            int commits = Repos.chainLength(r, Plain.MAIN) - 1;
            System.out.println("successes=" + successes.get() + " commitsInHistory=" + commits);
            assertEquals(successes.get(), commits, "updates reported successful but missing from the branch");
        }
    }
}
