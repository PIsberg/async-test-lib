package com.example;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

/** Shared helpers: a bare repository on disk and commits written straight through plumbing. */
public final class Repos {
    private Repos() {}

    public static File create(boolean reftable) throws Exception {
        File dir = Files.createTempDirectory("jgit-probe").toFile();
        try (Repository r = new FileRepositoryBuilder().setGitDir(dir).setBare().build()) {
            r.create(true);
            if (reftable) {
                ((FileRepository) r).convertRefStorage("reftable", false, false);
            }
        }
        return dir;
    }

    public static Repository open(File dir) throws IOException {
        return new FileRepositoryBuilder().setGitDir(dir).setBare().setMustExist(true).build();
    }

    public static ObjectId commit(Repository r, ObjectId parent, String message) throws IOException {
        try (ObjectInserter ins = r.newObjectInserter()) {
            CommitBuilder c = new CommitBuilder();
            c.setTreeId(ins.insert(new TreeFormatter()));
            if (parent != null) {
                c.setParentId(parent);
            }
            PersonIdent who = new PersonIdent("p", "p@example.com");
            c.setAuthor(who);
            c.setCommitter(who);
            c.setMessage(message);
            ObjectId id = ins.insert(c);
            ins.flush();
            return id;
        }
    }

    public static int chainLength(Repository r, String ref) throws IOException {
        Ref tip = r.exactRef(ref);
        if (tip == null) {
            return 0;
        }
        int n = 0;
        try (RevWalk walk = new RevWalk(r)) {
            walk.markStart(walk.parseCommit(tip.getObjectId()));
            for (RevCommit ignored : walk) {
                n++;
            }
        }
        return n;
    }
}
