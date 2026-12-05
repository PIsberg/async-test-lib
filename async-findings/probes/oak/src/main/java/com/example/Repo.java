package com.example;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import javax.jcr.Repository;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import org.apache.jackrabbit.oak.Oak;
import org.apache.jackrabbit.oak.jcr.Jcr;
import org.apache.jackrabbit.oak.segment.SegmentNodeStoreBuilders;
import org.apache.jackrabbit.oak.segment.file.FileStore;
import org.apache.jackrabbit.oak.segment.file.FileStoreBuilder;
import org.apache.jackrabbit.oak.spi.state.NodeStore;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;

/** An Oak JCR repository on the in-memory or the segment tar node store, every other option at its default. */
public final class Repo implements AutoCloseable {
    public final Repository repository;
    private final FileStore files;

    public Repo(String kind) throws Exception {
        NodeStore store;
        if (kind.equals("segment")) {
            File dir = Files.createTempDirectory("oak").toFile();
            files = FileStoreBuilder.fileStoreBuilder(dir).build();
            store = SegmentNodeStoreBuilders.builder(files).build();
        } else {
            files = null;
            store = new MemoryNodeStore();
        }
        repository = new Jcr(new Oak(store)).createRepository();
    }

    public Session login() throws RepositoryException {
        return repository.login(new SimpleCredentials("admin", "admin".toCharArray()));
    }

    @Override
    public void close() {
        if (repository instanceof org.apache.jackrabbit.api.JackrabbitRepository r) {
            r.shutdown();
        }
        if (files != null) {
            files.close();
        }
    }
}
