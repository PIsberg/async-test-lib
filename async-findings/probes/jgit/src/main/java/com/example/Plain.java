package com.example;

import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

/** Plain JGit, no async-test-lib: does an update JGit reported as successful survive? */
public final class Plain {
    static final String MAIN = "refs/heads/main";

    public static void main(String[] args) throws Exception {
        for (boolean reftable : new boolean[] {false, true}) {
            for (boolean shared : new boolean[] {true, false}) {
                cas(reftable, shared, 1, false);
                cas(reftable, shared, 8, false);
                cas(reftable, shared, 8, true);
                batch(reftable, shared, 6);
                createDelete(reftable, shared, 6);
            }
        }
        porcelain(1);
        porcelain(8);
    }

    static Thread packer(File dir, boolean reftable, AtomicBoolean stop, AtomicInteger packs, Map<String, Integer> errors) {
        Thread t = new Thread(() -> {
            try (Repository r = Repos.open(dir)) {
                while (!stop.get()) {
                    try {
                        new Git(r).packRefs().setAll(true).call();
                        packs.incrementAndGet();
                    } catch (Exception e) {
                        errors.merge("packer " + e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
                    }
                }
            } catch (Exception e) {
                errors.merge("packer open " + e, 1, Integer::sum);
            }
        });
        t.start();
        return t;
    }

    static void run(int threads, Callable<Void> body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            fs.add(pool.submit(() -> { start.await(); return body.call(); }));
        }
        for (Future<?> f : fs) {
            f.get(300, TimeUnit.SECONDS);
        }
        pool.shutdown();
    }

    /** Compare-and-swap commits onto one branch: successes must equal the length of the history. */
    static void cas(boolean reftable, boolean shared, int writers, boolean pack) throws Exception {
        File dir = Repos.create(reftable);
        AtomicInteger ok = new AtomicInteger();
        Map<String, Integer> results = new ConcurrentSkipListMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger packs = new AtomicInteger();
        try (Repository common = Repos.open(dir)) {
            Thread p = pack ? packer(dir, reftable, stop, packs, results) : null;
            run(writers, () -> {
                Repository r = shared ? common : Repos.open(dir);
                for (int i = 0; i < 100; i++) {
                    try {
                        Ref tip = r.exactRef(MAIN);
                        ObjectId old = tip == null ? ObjectId.zeroId() : tip.getObjectId();
                        ObjectId next = Repos.commit(r, tip == null ? null : old, Thread.currentThread().getName() + i);
                        RefUpdate u = r.updateRef(MAIN);
                        u.setExpectedOldObjectId(old);
                        u.setNewObjectId(next);
                        RefUpdate.Result res = u.update();
                        results.merge(res.name(), 1, Integer::sum);
                        if (res == RefUpdate.Result.NEW || res == RefUpdate.Result.FAST_FORWARD) {
                            ok.incrementAndGet();
                        }
                    } catch (Exception e) {
                        results.merge(e.getClass().getSimpleName() + ": " + trim(e), 1, Integer::sum);
                    }
                }
                if (!shared) r.close();
                return null;
            });
            stop.set(true);
            if (p != null) p.join();
        }
        try (Repository r = Repos.open(dir)) {
            int len = Repos.chainLength(r, MAIN);
            System.out.println("cas reftable=" + reftable + " shared=" + shared + " writers=" + writers + " pack=" + pack
                    + " ok=" + ok + " history=" + len + " lost=" + (ok.get() - len) + " packs=" + packs + " " + results);
        }
    }

    /** Atomic batches moving two branches together: both must always end on the same commit. */
    static void batch(boolean reftable, boolean shared, int writers) throws Exception {
        File dir = Repos.create(reftable);
        AtomicInteger ok = new AtomicInteger();
        Map<String, Integer> results = new ConcurrentSkipListMap<>();
        try (Repository common = Repos.open(dir)) {
            run(writers, () -> {
                Repository r = shared ? common : Repos.open(dir);
                for (int i = 0; i < 60; i++) {
                    try (RevWalk walk = new RevWalk(r)) {
                        Ref tip = r.exactRef("refs/heads/a");
                        ObjectId old = tip == null ? ObjectId.zeroId() : tip.getObjectId();
                        ObjectId next = Repos.commit(r, tip == null ? null : old, Thread.currentThread().getName() + i);
                        BatchRefUpdate b = r.getRefDatabase().newBatchUpdate();
                        b.setAtomic(true);
                        b.addCommand(new ReceiveCommand(old, next, "refs/heads/a"));
                        b.addCommand(new ReceiveCommand(old, next, "refs/heads/b"));
                        b.execute(walk, NullProgressMonitor.INSTANCE);
                        List<ReceiveCommand.Result> rs = b.getCommands().stream().map(ReceiveCommand::getResult).toList();
                        results.merge(rs.toString(), 1, Integer::sum);
                        if (rs.stream().allMatch(x -> x == ReceiveCommand.Result.OK)) ok.incrementAndGet();
                    } catch (Exception e) {
                        results.merge(e.getClass().getSimpleName() + ": " + trim(e), 1, Integer::sum);
                    }
                }
                if (!shared) r.close();
                return null;
            });
        }
        try (Repository r = Repos.open(dir)) {
            int a = Repos.chainLength(r, "refs/heads/a");
            int b = Repos.chainLength(r, "refs/heads/b");
            System.out.println("batch reftable=" + reftable + " shared=" + shared + " writers=" + writers
                    + " ok=" + ok + " historyA=" + a + " historyB=" + b + " " + results);
        }
    }

    /** Each thread creates and deletes its own branches while refs are packed underneath. */
    static void createDelete(boolean reftable, boolean shared, int writers) throws Exception {
        File dir = Repos.create(reftable);
        Map<String, Integer> results = new ConcurrentSkipListMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger packs = new AtomicInteger();
        AtomicInteger missing = new AtomicInteger();
        AtomicInteger resurrected = new AtomicInteger();
        ObjectId c;
        try (Repository r = Repos.open(dir)) {
            c = Repos.commit(r, null, "base");
        }
        Set<String> shouldExist = ConcurrentHashMap.newKeySet();
        Set<String> shouldNot = ConcurrentHashMap.newKeySet();
        try (Repository common = Repos.open(dir)) {
            Thread p = packer(dir, reftable, stop, packs, results);
            run(writers, () -> {
                Repository r = shared ? common : Repos.open(dir);
                for (int i = 0; i < 40; i++) {
                    String name = "refs/heads/" + Thread.currentThread().getName() + "-" + i;
                    try {
                        RefUpdate u = r.updateRef(name);
                        u.setNewObjectId(c);
                        RefUpdate.Result created = u.update();
                        if (created != RefUpdate.Result.NEW) { results.merge("create " + created, 1, Integer::sum); continue; }
                        if (r.exactRef(name) == null) missing.incrementAndGet();
                        if (i % 2 == 0) { shouldExist.add(name); continue; }
                        RefUpdate d = r.updateRef(name);
                        d.setForceUpdate(true);
                        RefUpdate.Result deleted = d.delete();
                        if (deleted != RefUpdate.Result.FORCED) { results.merge("delete " + deleted, 1, Integer::sum); continue; }
                        shouldNot.add(name);
                        if (r.exactRef(name) != null) resurrected.incrementAndGet();
                    } catch (Exception e) {
                        results.merge(e.getClass().getSimpleName() + ": " + trim(e), 1, Integer::sum);
                    }
                }
                if (!shared) r.close();
                return null;
            });
            stop.set(true);
            p.join();
        }
        try (Repository r = Repos.open(dir)) {
            long gone = shouldExist.stream().filter(n -> exact(r, n) == null).count();
            long back = shouldNot.stream().filter(n -> exact(r, n) != null).count();
            System.out.println("createDelete reftable=" + reftable + " shared=" + shared + " writers=" + writers
                    + " kept=" + shouldExist.size() + " keptButGone=" + gone + " deleted=" + shouldNot.size() + " deletedButBack=" + back
                    + " invisibleAfterCreate=" + missing + " visibleAfterDelete=" + resurrected + " packs=" + packs + " " + results);
        }
    }

    /** Porcelain commits through one shared Git object. */
    static void porcelain(int writers) throws Exception {
        File dir = java.nio.file.Files.createTempDirectory("jgit-work").toFile();
        Set<ObjectId> made = ConcurrentHashMap.newKeySet();
        Map<String, Integer> results = new ConcurrentSkipListMap<>();
        try (Git git = Git.init().setDirectory(dir).call()) {
            git.commit().setAllowEmpty(true).setMessage("base").setSign(false).call();
            run(writers, () -> {
                for (int i = 0; i < 50; i++) {
                    try {
                        made.add(git.commit().setAllowEmpty(true).setSign(false).setMessage(Thread.currentThread().getName() + i).call().getId().copy());
                        results.merge("ok", 1, Integer::sum);
                    } catch (Exception e) {
                        results.merge(e.getClass().getSimpleName() + ": " + trim(e), 1, Integer::sum);
                    }
                }
                return null;
            });
            Set<ObjectId> reachable = new HashSet<>();
            for (RevCommit rc : git.log().call()) reachable.add(rc.getId().copy());
            long lost = made.stream().filter(id -> !reachable.contains(id)).count();
            System.out.println("porcelain writers=" + writers + " returned=" + made.size() + " unreachable=" + lost + " " + results);
        }
    }

    static Ref exact(Repository r, String n) {
        try { return r.exactRef(n); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    static String trim(Throwable e) {
        String m = String.valueOf(e.getMessage()).replaceAll("[0-9a-f]{40}", "<id>").replaceAll("[A-Za-z]:\\\\\\S+", "<path>");
        return m.length() > 90 ? m.substring(0, 90) : m;
    }
}
