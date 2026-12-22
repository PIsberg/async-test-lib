package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code close()} of a user subclass of a type another table substitutes ends the holds of the
 * locks the subclass owns, as the close weaver's own call would have (#2250). The substitution takes
 * the call first, so {@code lockOwnerClosing} never runs for it: a lock the subclass's
 * {@code close()} releases without {@code unlock()} stayed held, and every later access on that
 * thread read as guarded by it.
 */
class SubstitutedCloseReleasesOwnedLockTest {

    @TempDir
    Path dir;

    @AfterEach
    void nothingLeftHeld() {
        HeldLocks.clear();
    }

    /** One user subclass of each substituted owner; each nests its lock class, as #1986's owner does. */
    static final class ClosingExecutor extends AbstractExecutorService {
        final Lock lock = new Gate();
        private volatile boolean shut;

        /** Whether the gate was still recorded as held when this close ran. */
        boolean heldAtClose;

        @Override
        public void close() {
            heldAtClose = HeldLocks.holds(lock);
            shut = true; // releases the gate without unlock(), and ends the pool
        }

        @Override
        public void shutdown() {
            shut = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shut = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shut;
        }

        @Override
        public boolean isTerminated() {
            return shut;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shut;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }

        final class Gate extends NoopLock {
        }
    }

    static final class ClosingFile extends RandomAccessFile {
        final Lock lock = new Gate();

        /** Whether the gate was still recorded as held when this close ran. */
        boolean heldAtClose;

        ClosingFile(File file) throws IOException {
            super(file, "rw");
        }

        @Override
        public void close() throws IOException {
            heldAtClose = HeldLocks.holds(lock);
            super.close();
        }

        final class Gate extends NoopLock {
        }
    }

    static final class ClosingZip extends ZipFile {
        final Lock lock = new Gate();

        ClosingZip(File file) throws IOException {
            super(file);
        }

        final class Gate extends NoopLock {
        }
    }

    static final class ClosingDeflater extends Deflater {
        final Lock lock = new Gate();

        final class Gate extends NoopLock {
        }
    }

    static final class ClosingInflater extends Inflater {
        final Lock lock = new Gate();

        final class Gate extends NoopLock {
        }
    }

    /** A lock with no state of its own; the holds under test are the ones {@link HeldLocks} keeps. */
    abstract static class NoopLock implements Lock {
        @Override
        public void lock() {
            // the hold is HeldLocks'
        }

        @Override
        public void lockInterruptibly() {
            // the hold is HeldLocks'
        }

        @Override
        public boolean tryLock() {
            return true;
        }

        @Override
        public boolean tryLock(long time, TimeUnit unit) {
            return true;
        }

        @Override
        public void unlock() {
            // released by the owner's close
        }

        @Override
        public Condition newCondition() {
            throw new UnsupportedOperationException();
        }
    }

    private File zipWithOneEntry() throws IOException {
        File file = dir.resolve("one.zip").toFile();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            out.putNextEntry(new ZipEntry("a"));
            out.write("a".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return file;
    }

    @Test
    @DisplayName("a user ExecutorService's substituted close() ends the holds of its locks")
    void executorClose() {
        ClosingExecutor pool = new ClosingExecutor();
        HeldLocks.acquired(pool.lock);
        AgentConcurrencyUtilHooks.closeExecutor(pool);
        assertFalse(HeldLocks.holds(pool.lock), "the pool's close released its gate");
        assertFalse(pool.heldAtClose, "released before the close runs, so a lock the close takes "
                + "is not nested inside the gate");
    }

    @Test
    @DisplayName("a user RandomAccessFile's substituted close() ends the holds of its locks")
    void fileClose() throws IOException {
        ClosingFile file = new ClosingFile(dir.resolve("f").toFile());
        HeldLocks.acquired(file.lock);
        AgentCloseHooks.rafClose(file);
        assertFalse(HeldLocks.holds(file.lock), "the file's close released its gate");
        assertFalse(file.heldAtClose, "released before the close runs");
    }

    @Test
    @DisplayName("a user ZipFile's substituted close() ends the holds of its locks")
    void zipClose() throws IOException {
        ClosingZip zip = new ClosingZip(zipWithOneEntry());
        HeldLocks.acquired(zip.lock);
        AgentCloseHooks.zipClose(zip);
        assertFalse(HeldLocks.holds(zip.lock), "the zip's close released its gate");
    }

    @Test
    @DisplayName("a user Deflater's or Inflater's substituted close() ends the holds of its locks")
    void zlibClose() {
        ClosingDeflater deflater = new ClosingDeflater();
        ClosingInflater inflater = new ClosingInflater();
        HeldLocks.acquired(deflater.lock);
        HeldLocks.acquired(inflater.lock);
        AgentSharedInstanceHooks.close(deflater);
        assertFalse(HeldLocks.holds(deflater.lock), "the deflater's close released its gate");
        assertTrue(HeldLocks.holds(inflater.lock), "and only its own");
        AgentSharedInstanceHooks.close(inflater);
        assertFalse(HeldLocks.holds(inflater.lock), "the inflater's close released its gate");
    }

    @Test
    @DisplayName("another object's close releases nothing of this one")
    void anotherObjectsCloseReleasesNothing() throws IOException {
        try (ClosingFile owner = new ClosingFile(dir.resolve("g").toFile());
             RandomAccessFile plain = new RandomAccessFile(dir.resolve("h").toFile(), "rw")) {
            HeldLocks.acquired(owner.lock);
            AgentCloseHooks.rafClose(plain);
            assertTrue(HeldLocks.holds(owner.lock), "a plain file's close is not the owner's");
        }
    }
}
