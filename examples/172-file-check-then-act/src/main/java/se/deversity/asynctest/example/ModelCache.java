package se.deversity.asynctest.example;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Keeps downloaded models in a directory.
 *
 * <p>{@link #fetchInPlace} checks, downloads and writes. Two requests for one model both find it
 * missing and both write it under its final name, and a third that arrives meanwhile reads half of
 * it. {@link #fetch} is the fix: one download at a time, written to a temporary file and moved into
 * place once it is complete.
 */
public final class ModelCache {

    /** Where the bytes come from. */
    public interface Source {
        byte[] download() throws IOException, InterruptedException;
    }

    /** Told of each check and write, so a test can watch. */
    public interface Probe {
        Probe NONE = new Probe() { };

        default void absent(Path file) { }

        default void writing(Path file) { }
    }

    private final Path dir;
    private final Source source;
    private final Probe probe;

    public ModelCache(Path dir, Source source, Probe probe) {
        this.dir = dir;
        this.source = source;
        this.probe = probe;
    }

    /** The bug: by the time of the write the check may no longer hold. */
    public Path fetchInPlace(String name) throws IOException, InterruptedException {
        Path model = dir.resolve(name);
        if (!Files.exists(model)) {
            probe.absent(model);
            byte[] bytes = source.download();
            probe.writing(model);
            Files.write(model, bytes);
        }
        return model;
    }

    /** The fix: check and write under one lock, and readers only ever see a whole file. */
    public synchronized Path fetch(String name) throws IOException, InterruptedException {
        Path model = dir.resolve(name);
        if (!Files.exists(model)) {
            probe.absent(model);
            Path part = Files.write(Files.createTempFile(dir, name, ".part"), source.download());
            probe.writing(model);
            Files.move(part, model, StandardCopyOption.ATOMIC_MOVE);
        }
        return model;
    }
}
