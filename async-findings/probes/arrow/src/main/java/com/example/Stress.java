package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.arrow.memory.*;

/** Agent-free stress modes: refcount, transfer, children, shared. Prints RESULT lines. */
public class Stress {
    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "all";
        int threads = Integer.getInteger("threads", 8), iters = Integer.getInteger("iters", 200_000);
        if (mode.equals("refcount") || mode.equals("all")) refcount(threads, iters);
        if (mode.equals("transfer") || mode.equals("all")) transfer(threads, iters / 10);
        if (mode.equals("shared") || mode.equals("all")) shared(threads, iters / 10);
        if (mode.equals("children") || mode.equals("all")) children(threads, iters / 10);
        if (mode.equals("reserve") || mode.equals("all")) reserve(threads, iters);
    }

    static void run(int threads, ThrowingRunnable r) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) fs.add(ex.submit(() -> { r.run(); return null; }));
        for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
        ex.shutdownNow();
    }
    interface ThrowingRunnable { void run() throws Exception; }

    /** every thread retains then releases a shared buffer; end state must be refcount 1 and zero leak. */
    static void refcount(int threads, int iters) throws Exception {
        try (RootAllocator root = new RootAllocator(Long.MAX_VALUE)) {
            ArrowBuf buf = root.buffer(1024);
            run(threads, () -> { for (int i = 0; i < iters; i++) { buf.getReferenceManager().retain(); buf.getReferenceManager().release(); } });
            int rc = buf.refCnt(); long mem = root.getAllocatedMemory();
            buf.close();
            System.out.println("RESULT refcount refCntAfter=" + rc + " allocatedBeforeClose=" + mem + " allocatedAfter=" + root.getAllocatedMemory());
        }
    }

    /** each thread owns buffers and moves ownership between three children, releasing both; sums must return to zero. */
    static void transfer(int threads, int iters) throws Exception {
        AtomicLong errors = new AtomicLong();
        try (RootAllocator root = new RootAllocator(Long.MAX_VALUE)) {
            BufferAllocator[] kids = { root.newChildAllocator("a", 0, 1L << 30), root.newChildAllocator("b", 0, 1L << 30), root.newChildAllocator("c", 4096, 1L << 30) };
            run(threads, () -> {
                var rnd = ThreadLocalRandom.current();
                for (int i = 0; i < iters; i++) {
                    try {
                        ArrowBuf b = kids[rnd.nextInt(3)].buffer(1000);
                        ArrowBuf t = b.getReferenceManager().transferOwnership(b, kids[rnd.nextInt(3)]).getTransferredBuffer();
                        b.close(); t.close();
                    } catch (Throwable e) { if (errors.incrementAndGet() < 3) e.printStackTrace(System.out); }
                }
            });
            long sum = 0; for (BufferAllocator k : kids) sum += k.getAllocatedMemory();
            System.out.println("RESULT transfer errors=" + errors + " rootAllocated=" + root.getAllocatedMemory() + " kidsSum=" + sum);
            for (BufferAllocator k : kids) k.close();
        }
    }

    /** one buffer, many threads transfer it to random children concurrently; accounting must sum to its size. */
    static void shared(int threads, int iters) throws Exception {
        AtomicLong errors = new AtomicLong();
        try (RootAllocator root = new RootAllocator(Long.MAX_VALUE)) {
            BufferAllocator[] kids = { root.newChildAllocator("a", 0, 1L << 30), root.newChildAllocator("b", 0, 1L << 30), root.newChildAllocator("c", 0, 1L << 30), root.newChildAllocator("d", 0, 1L << 30) };
            ArrowBuf b = kids[0].buffer(1000);
            run(threads, () -> {
                var rnd = ThreadLocalRandom.current();
                for (int i = 0; i < iters; i++) {
                    try { b.getReferenceManager().transferOwnership(b, kids[rnd.nextInt(4)]).getTransferredBuffer().close(); }
                    catch (Throwable e) { if (errors.incrementAndGet() < 3) e.printStackTrace(System.out); }
                }
            });
            long sum = 0; for (BufferAllocator k : kids) sum += k.getAllocatedMemory();
            long rootMem = root.getAllocatedMemory();
            b.close();
            System.out.println("RESULT shared errors=" + errors + " rootAllocated=" + rootMem + " kidsSum=" + sum + " (expect 1000/1000) afterClose=" + root.getAllocatedMemory());
            for (BufferAllocator k : kids) k.close();
        }
    }

    /** children created, used and closed concurrently under one parent; getChildAllocators read meanwhile. */
    static void children(int threads, int iters) throws Exception {
        AtomicLong errors = new AtomicLong();
        try (RootAllocator root = new RootAllocator(1L << 30)) {
            run(threads, () -> {
                for (int i = 0; i < iters; i++) {
                    try (BufferAllocator c = root.newChildAllocator("c", 0, 1 << 20); ArrowBuf b = c.buffer(100)) {
                        root.getChildAllocators(); root.getAllocatedMemory();
                    } catch (Throwable e) { if (errors.incrementAndGet() < 3) e.printStackTrace(System.out); }
                }
            });
            System.out.println("RESULT children errors=" + errors + " childrenLeft=" + root.getChildAllocators().size() + " allocated=" + root.getAllocatedMemory());
        }
    }

    /** child with reservation: allocate and free concurrently; parent must return to zero. */
    static void reserve(int threads, int iters) throws Exception {
        AtomicLong errors = new AtomicLong();
        try (RootAllocator root = new RootAllocator(1L << 20)) {
            BufferAllocator c = root.newChildAllocator("r", 512, 1 << 19);
            run(threads, () -> {
                for (int i = 0; i < iters; i++) {
                    try (ArrowBuf b = c.buffer(300)) { } catch (Throwable e) { if (errors.incrementAndGet() < 3) e.printStackTrace(System.out); }
                }
            });
            long during = root.getAllocatedMemory(), child = c.getAllocatedMemory();
            c.close();
            System.out.println("RESULT reserve errors=" + errors + " childAllocated=" + child + " rootAllocatedWithReservation=" + during + " rootAfterChildClose=" + root.getAllocatedMemory());
        }
    }
}
