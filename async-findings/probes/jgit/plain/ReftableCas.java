import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

/**
 * No async-test-lib: two threads share one Repository and advance refs/heads/main 200 times each with
 * compare-and-swap RefUpdates. Every update that returns FAST_FORWARD must be a commit in the history.
 * Run from probes/jgit after mvn dependency:build-classpath -Dmdep.outputFile=target/cp.txt:
 * java -cp "$(cat target/cp.txt)" plain/ReftableCas.java [files]
 * 2026-12-06, JGit 7.8.1, JDK 21, Windows: reftable 393, 391, 396 successes for 200 commits; files 115 for 115.
 */
public class ReftableCas {
    public static void main(String[] args) throws Exception {
        boolean reftable = !"files".equals(args.length > 0 ? args[0] : "");
        File dir = Files.createTempDirectory("cas").toFile();
        try (Repository r = new FileRepositoryBuilder().setGitDir(dir).setBare().build()) {
            r.create(true);
            if (reftable) ((FileRepository) r).convertRefStorage("reftable", false, false);
        }
        try (Repository repo = new FileRepositoryBuilder().setGitDir(dir).setBare().setMustExist(true).build()) {
            update(repo, null, commit(repo, null));
            AtomicInteger successes = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CyclicBarrier start = new CyclicBarrier(2);
            Callable<Void> writer = () -> {
                start.await();
                for (int i = 0; i < 200; i++) {
                    ObjectId old = repo.exactRef("refs/heads/main").getObjectId();
                    if (update(repo, old, commit(repo, old)) == RefUpdate.Result.FAST_FORWARD) successes.incrementAndGet();
                }
                return null;
            };
            for (Future<Void> f : pool.invokeAll(java.util.List.of(writer, writer))) f.get();
            pool.shutdown();
            int history = -1; // the base commit is not an update
            try (RevWalk walk = new RevWalk(repo)) {
                walk.markStart(walk.parseCommit(repo.exactRef("refs/heads/main").getObjectId()));
                for (var ignored : walk) history++;
            }
            System.out.println((reftable ? "reftable" : "files") + ": updates that returned FAST_FORWARD=" + successes + ", commits in history=" + history);
        }
    }

    static RefUpdate.Result update(Repository repo, ObjectId expectedOld, ObjectId next) throws Exception {
        RefUpdate u = repo.updateRef("refs/heads/main");
        u.setExpectedOldObjectId(expectedOld == null ? ObjectId.zeroId() : expectedOld);
        u.setNewObjectId(next);
        return u.update();
    }

    static ObjectId commit(Repository repo, ObjectId parent) throws Exception {
        try (ObjectInserter ins = repo.newObjectInserter()) {
            CommitBuilder c = new CommitBuilder();
            c.setTreeId(ins.insert(new TreeFormatter()));
            if (parent != null) c.setParentId(parent);
            PersonIdent who = new PersonIdent("t", "t@example.com");
            c.setAuthor(who);
            c.setCommitter(who);
            c.setMessage(Thread.currentThread().getName() + " " + System.nanoTime());
            ObjectId id = ins.insert(c);
            ins.flush();
            return id;
        }
    }
}
