package com.example.regressions.rocketmq;

import org.apache.rocketmq.broker.BrokerController;
import org.apache.rocketmq.store.DefaultMessageStore;
import org.apache.rocketmq.store.MappedFileQueue;
import org.apache.rocketmq.store.PutMessageLock;
import org.apache.rocketmq.store.kv.CompactionLog;
import org.apache.rocketmq.store.kv.CompactionStore;
import org.apache.rocketmq.store.logfile.MappedFile;
import org.apache.rocketmq.store.queue.SparseConsumeQueue;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Stands in for the live file list of one compaction log queue, and of its consume queue, so that
 * the gap in {@code CompactionLog.replaceFiles} between {@code getMappedFiles().clear()} and
 * {@code addAll(...)} lasts {@value #PAUSE_MS} ms instead of about a microsecond.
 *
 * <p>Why: unwidened, the report saw a writer meet that gap 2 times in 261 compaction rounds, and 4
 * of 7 runs of 120 to 300 s lost keys, which no test of a few minutes reaches reliably. The report
 * confirmed the cause with a 20 ms sleep at the same place, patched into the library, and lost
 * 1,743 and 1,650 keys in 2 runs of 40 s. This class makes the same pause without patching: it is
 * the released 5.5.1 code that clears the list, rolls a writer's file into the empty list and
 * fills it again. The pause holds no lock, so it shows a writer nothing the released code does not
 * already let it see; a release that swaps the list under the put lock, or in one step, leaves no
 * gap to widen and turns the buggy test red.
 *
 * <p>With {@code underPutLock}, the swap takes the compaction log's own {@code putMessageLock}
 * from the first copy of the live list in {@code replaceFiles} until {@code replaceCqFiles} has
 * filled the consume queue list again, which is the candidate fix of the report
 * ({@code patch/swap-under-put-lock.py}). The pause is kept, so the twin differs only in the lock.
 */
final class SwapWindow extends CopyOnWriteArrayList<MappedFile> {

    static final long PAUSE_MS = 20;

    private static final StackWalker STACK = StackWalker.getInstance();

    /** Both lists of one compaction log share one, so the lock taken at the log is let go at the consume queue. */
    static final class Swap {
        final PutMessageLock putLock;
        final AtomicInteger swaps = new AtomicInteger();
        final AtomicInteger rolledIntoEmptyLog = new AtomicInteger();
        private boolean held;

        Swap(PutMessageLock putLock) {
            this.putLock = putLock;
        }

        /** Called on the one compaction thread of this log; a log never compacts on two threads at once. */
        void take() {
            if (putLock != null && !held) {
                putLock.lock();
                held = true;
            }
        }

        void release() {
            if (held) {
                held = false;
                putLock.unlock();
            }
        }
    }

    private final Swap swap;
    private final boolean log;
    private volatile boolean emptied;

    private SwapWindow(Collection<MappedFile> files, Swap swap, boolean log) {
        super(files);
        this.swap = swap;
        this.log = log;
    }

    private static boolean calledFrom(String method) {
        return STACK.walk(frames -> frames.anyMatch(f ->
                f.getClassName().equals(CompactionLog.class.getName()) && f.getMethodName().equals(method)));
    }

    private boolean swapping() {
        return calledFrom(log ? "replaceFiles" : "replaceCqFiles");
    }

    @Override
    public Stream<MappedFile> stream() {
        if (log && swapping()) {
            swap.take(); // a no-op without underPutLock
        }
        return super.stream();
    }

    @Override
    public void clear() {
        if (!swapping()) {
            super.clear();
            return;
        }
        swap.take();
        super.clear();
        if (log) {
            emptied = true;
            swap.swaps.incrementAndGet();
            EmbeddedBroker.sleep(PAUSE_MS);
        }
    }

    @Override
    public boolean addAll(Collection<? extends MappedFile> files) {
        boolean changed = super.addAll(files);
        if (swapping()) {
            if (log) {
                emptied = false;
            } else {
                swap.release();
            }
        }
        return changed;
    }

    @Override
    public boolean add(MappedFile file) {
        // a writer's roll() adds the file it created; while the swap has emptied the list, that file is at offset 0
        if (log && emptied) {
            swap.rolledIntoEmptyLog.incrementAndGet();
        }
        return super.add(file);
    }

    /**
     * Puts a SwapWindow in place of the log and consume queue lists of every queue of this compacted
     * topic. Call it after each queue holds a message, so its compaction log exists, and before the
     * writes start, so nothing adds to the lists while they are copied; compaction needs 2 files,
     * so it has not run yet.
     */
    static Swap[] install(BrokerController broker, String topic, int queues, boolean underPutLock) throws Exception {
        CompactionStore store = ((DefaultMessageStore) broker.getMessageStore()).getCompactionStore();
        @SuppressWarnings("unchecked")
        Map<String, CompactionLog> logs = (Map<String, CompactionLog>) field(CompactionStore.class, "compactionLogTable").get(store);
        Swap[] swaps = new Swap[queues];
        for (int q = 0; q < queues; q++) {
            long end = System.currentTimeMillis() + 30_000;
            while (logs.get(topic + "_" + q) == null && System.currentTimeMillis() < end) {
                EmbeddedBroker.sleep(100);
            }
            CompactionLog compactionLog = logs.get(topic + "_" + q);
            if (compactionLog == null) {
                throw new IllegalStateException("no compaction log for queue " + q + " of " + topic);
            }
            Object current = field(CompactionLog.class, "current").get(compactionLog);
            MappedFileQueue logFiles = (MappedFileQueue) field(current.getClass(), "mappedFileQueue").get(current);
            SparseConsumeQueue cq = (SparseConsumeQueue) field(current.getClass(), "consumeQueue").get(current);
            PutMessageLock putLock = (PutMessageLock) field(CompactionLog.class, "putMessageLock").get(compactionLog);
            swaps[q] = new Swap(underPutLock ? putLock : null);
            replace(logFiles, new SwapWindow(logFiles.getMappedFiles(), swaps[q], true));
            replace(cq.getMappedFileQueue(), new SwapWindow(cq.getMappedFileQueue().getMappedFiles(), swaps[q], false));
        }
        return swaps;
    }

    private static void replace(MappedFileQueue queue, SwapWindow files) throws ReflectiveOperationException {
        field(MappedFileQueue.class, "mappedFiles").set(queue, files);
        if (queue.getMappedFiles() != files) {
            throw new IllegalStateException("the file list of " + queue.getStorePath() + " was not replaced");
        }
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}
