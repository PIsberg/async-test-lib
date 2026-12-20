package com.example.agentfixture;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileLock;

/**
 * A lock file opened with {@code new FileOutputStream(file)}, which empties it, only to take a
 * {@code FileLock} on it; and the same open followed by a write (#2242 review).
 */
public final class LockFileBean {

    private LockFileBean() {
    }

    /** {@return whether the file is there}, through a woven {@code File.exists} */
    public static boolean exists(File file) {
        return file.exists();
    }

    /** Creates the file empty, through a woven constructor. */
    public static void create(File file) throws IOException {
        new FileOutputStream(file).close();
    }

    /** Opens the file only to lock it, as a lock file is used: nothing is written. */
    public static boolean openAndLock(File file) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file); FileLock lock = out.getChannel().lock()) {
            return lock.isValid();
        }
    }

    /** Opens the file and writes it. */
    public static void openAndWrite(File file) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write('x');
        }
    }
}
