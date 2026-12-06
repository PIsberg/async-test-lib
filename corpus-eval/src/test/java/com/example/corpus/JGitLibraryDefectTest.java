package com.example.corpus;

import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.FileUtils;
import org.eclipse.jgit.util.SystemReader;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse JGit 7.8.1: on a reftable repository, threads sharing one {@code Repository} can all
 * win the same compare-and-swap. {@code RefUpdate} compares the expected old value against a read
 * taken before the reftable lock, and the write under the lock checks only that the table stack
 * is current, so a later writer replaces an earlier one and commits reported as successful are
 * lost (async-findings report 74, #1908; confirmed by a patch, not reported upstream).
 *
 * <p>No detector names it; the invariant does. Every worker of a round reads the branch tip,
 * writes a child commit and updates the branch expecting that tip; after a rendezvous no tip may
 * have been replaced by more than one winner. The twin makes the read, commit and update one step
 * under a lock.
 */
class JGitLibraryDefectTest {

    private static final String MAIN = "refs/heads/main";

    private static ObjectId commit(Repository repository, ObjectId parent, String message) throws IOException {
        try (ObjectInserter inserter = repository.newObjectInserter()) {
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(inserter.insert(new TreeFormatter()));
            if (parent != null) {
                commit.setParentId(parent);
            }
            PersonIdent who = new PersonIdent("corpus", "corpus@example.com");
            commit.setAuthor(who);
            commit.setCommitter(who);
            commit.setMessage(message);
            ObjectId id = inserter.insert(commit);
            inserter.flush();
            return id;
        }
    }

    /**
     * Points JGit's user, system and JGit configuration at empty files under {@code home}, so the
     * test neither reads the developer's {@code ~/.gitconfig}, nor runs {@code git} to find the
     * system one, nor writes the timestamp resolution it measures to {@code ~/.config/jgit}.
     */
    private static SystemReader isolatedFrom(SystemReader previous, File home) {
        return new SystemReader.Delegate(previous) {
            @Override
            public FileBasedConfig openUserConfig(Config parent, FS fs) {
                return new FileBasedConfig(parent, new File(home, "user.config"), fs);
            }

            @Override
            public FileBasedConfig openSystemConfig(Config parent, FS fs) {
                return new FileBasedConfig(parent, new File(home, "system.config"), fs);
            }

            @Override
            public FileBasedConfig openJGitConfig(Config parent, FS fs) {
                return new FileBasedConfig(parent, new File(home, "jgit.config"), fs);
            }
        };
    }

    private static void compareAndSwaps(boolean serialized) throws Throwable {
        File dir = Files.createTempDirectory("corpus-jgit").toFile();
        SystemReader previous = SystemReader.getInstance();
        SystemReader.setInstance(isolatedFrom(previous, dir));
        try {
            dir = new File(dir, "repository.git");
            try (Repository created = new FileRepositoryBuilder().setGitDir(dir).setBare().build()) {
                created.create(true);
                ((FileRepository) created).convertRefStorage("reftable", false, false);
            }
            try (Repository repository = new FileRepositoryBuilder().setGitDir(dir).setBare().setMustExist(true).build()) {
                RefUpdate first = repository.updateRef(MAIN);
                first.setNewObjectId(commit(repository, null, "base"));
                first.update();
                Map<ObjectId, AtomicInteger> winners = new ConcurrentHashMap<>();
                Lock lock = new ReentrantLock();
                AsyncTestRunner.run(config(4, serialized ? 10 : 50).build(), () -> {
                    if (serialized) {
                        lock.lock();
                    }
                    try {
                        ObjectId old = repository.exactRef(MAIN).getObjectId().copy();
                        RefUpdate update = repository.updateRef(MAIN);
                        update.setExpectedOldObjectId(old);
                        update.setNewObjectId(commit(repository, old, Thread.currentThread().getName() + " " + System.nanoTime()));
                        RefUpdate.Result result = update.update();
                        if (result == RefUpdate.Result.FAST_FORWARD) {
                            winners.computeIfAbsent(old, k -> new AtomicInteger()).incrementAndGet();
                        } else if (serialized) {
                            // alone, every update expects the current tip and must succeed
                            assertEquals(RefUpdate.Result.FAST_FORWARD, result, "a serialized update failed");
                        }
                    } finally {
                        if (serialized) {
                            lock.unlock();
                        }
                    }
                    AsyncTestContext.rendezvous(); // every update of the round has returned
                    winners.forEach((old, n) -> assertTrue(n.get() <= 1,
                            n + " compare-and-swaps expecting " + old.name() + " all succeeded"));
                });
            }
        } finally {
            SystemReader.setInstance(previous);
            FileUtils.delete(dir.getParentFile(), FileUtils.RECURSIVE | FileUtils.RETRY | FileUtils.IGNORE_ERRORS);
        }
    }

    @Test
    void sharedReftableRepositoryLetsTwoUpdatesWinOneTip() {
        Throwable thrown = assertThrows(Throwable.class, () -> compareAndSwaps(false));
        assertTrue(causeChain(thrown).contains("all succeeded"), causeChain(thrown));
    }

    @Test
    void oneUpdateAtATimeHasOneWinnerPerTip() throws Throwable {
        compareAndSwaps(true);
    }
}
