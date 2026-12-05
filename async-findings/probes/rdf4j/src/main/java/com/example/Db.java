package com.example;

import java.io.File;
import java.nio.file.Files;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.NotifyingSail;
import org.eclipse.rdf4j.sail.lmdb.LmdbStore;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;

/** The three stores RDF4J ships, each in a fresh directory. */
public final class Db {
    public static final ValueFactory VF = SimpleValueFactory.getInstance();
    public static final String[] STORES = {"memory", "native", "lmdb"};

    public static IRI iri(String local) {
        return VF.createIRI("urn:x:" + local);
    }

    public static NotifyingSail sail(String kind, File dir) {
        return switch (kind) {
            case "memory" -> new MemoryStore();
            case "native" -> new NativeStore(dir);
            case "lmdb" -> new LmdbStore(dir);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    public static File dir() throws Exception {
        return Files.createTempDirectory("rdf4j").toFile();
    }

    public static SailRepository open(String kind, File dir) {
        SailRepository r = new SailRepository(sail(kind, dir));
        r.init();
        return r;
    }
}
