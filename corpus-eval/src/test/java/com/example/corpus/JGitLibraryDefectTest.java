package com.example.corpus;

// caught-by #1908: SPEC SequentialSpec.winners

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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.OperationHistory;
import se.deversity.asynctest.SequentialSpec;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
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
 * writes a child commit and updates the branch expecting that tip, recorded as a claim on that
 * tip and checked against {@code SequentialSpec.winners(1)}: no tip may be replaced by more than
 * one winner (#1940). The twin makes the read, commit and update one step under a lock.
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

    /** {@return whether {@code update} moved the branch}, a claim on the tip it expected */
    private static boolean fastForwarded(RefUpdate update) {
        try {
            return update.update() == RefUpdate.Result.FAST_FORWARD;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
                OperationHistory<Repository> history = OperationHistory.of(() -> repository);
                Lock lock = new ReentrantLock();
                LibraryDefectRuns.run(config(4, serialized ? 10 : 50).build(), () -> {
                    if (serialized) {
                        lock.lock();
                    }
                    try {
                        ObjectId old = repository.exactRef(MAIN).getObjectId().copy();
                        RefUpdate update = repository.updateRef(MAIN);
                        update.setExpectedOldObjectId(old);
                        update.setNewObjectId(commit(repository, old, Thread.currentThread().getName() + " " + System.nanoTime()));
                        boolean won = history.call("claim", old.name(), () -> fastForwarded(update));
                        if (serialized) {
                            // alone, every update expects the current tip and must succeed
                            assertTrue(won, "a serialized update failed");
                        }
                    } finally {
                        if (serialized) {
                            lock.unlock();
                        }
                    }
                });
                history.assertLinearizable(SequentialSpec.winners(1));
            }
        } finally {
            SystemReader.setInstance(previous);
            FileUtils.delete(dir.getParentFile(), FileUtils.RECURSIVE | FileUtils.RETRY | FileUtils.IGNORE_ERRORS);
        }
    }

    @Test
    @Tag("async-finding-1908")
    void sharedReftableRepositoryLetsTwoUpdatesWinOneTip() {
        Throwable thrown = assertThrows(Throwable.class, () -> compareAndSwaps(false));
        assertTrue(causeChain(thrown).contains("is not linearizable"), causeChain(thrown));
    }

    @Test
    void oneUpdateAtATimeHasOneWinnerPerTip() throws Throwable {
        compareAndSwaps(true);
    }
}
