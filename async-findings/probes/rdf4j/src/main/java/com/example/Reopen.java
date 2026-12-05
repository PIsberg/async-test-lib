package com.example;

import static com.example.Db.iri;

import java.io.File;
import java.nio.file.Files;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.lmdb.LmdbStore;
import org.eclipse.rdf4j.sail.lmdb.config.LmdbStoreConfig;

/**
 * No async-test-lib, one thread. "write dir" creates an LmdbStore with one statement and shuts it down,
 * "read dir" opens it again, no argument does both. -DtripleIndexes=spoc,posc and -DtermIndexes=spoc,cspo set
 * the index settings explicitly (the second by reflection, so this still compiles where the setter is missing).
 */
public final class Reopen {
    public static void main(String[] args) throws Exception {
        File dir = args.length > 1 ? new File(args[1]) : Db.dir();
        String what = args.length > 0 ? args[0] : "both";
        if (!what.equals("read")) {
            SailRepository repo = open(dir);
            try (RepositoryConnection c = repo.getConnection()) {
                c.add(iri("s"), iri("p"), iri("o"));
            }
            repo.shutDown();
            File props = new File(dir, "store.properties");
            System.out.println("RESULT written; store.properties: " + (props.isFile()
                    ? String.join(" | ", Files.readAllLines(props.toPath()).stream().filter(l -> !l.startsWith("#")).toList())
                    : "no file"));
        }
        if (!what.equals("write")) {
            try {
                SailRepository again = open(dir);
                try (RepositoryConnection c = again.getConnection()) {
                    System.out.println("RESULT reopen: ok, " + c.size() + " statement");
                }
                again.shutDown();
            } catch (Exception e) {
                System.out.println("RESULT reopen: FAILED " + Serial.brief(e));
                e.printStackTrace(System.out);
            }
        }
        Runtime.getRuntime().halt(0);
    }

    static SailRepository open(File dir) throws Exception {
        LmdbStoreConfig config = new LmdbStoreConfig();
        String triples = System.getProperty("tripleIndexes");
        if (triples != null) {
            config.setTripleIndexes(triples);
        }
        String terms = System.getProperty("termIndexes");
        if (terms != null) {
            LmdbStoreConfig.class.getMethod("setTripleTermIndexes", String.class).invoke(config, terms);
        }
        SailRepository r = new SailRepository(new LmdbStore(dir, config));
        r.init();
        return r;
    }
}
