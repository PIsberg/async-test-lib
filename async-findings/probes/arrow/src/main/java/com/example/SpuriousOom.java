package com.example;

import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.memory.*;

/**
 * Plain-Java repro: allocator limit 1000, 100 bytes held, so 900 bytes of headroom. Thread A keeps
 * asking for 1000 (always over the limit, legitimately refused); threads B allocate and free 64 bytes
 * (always fits). Accountant.allocate adds the size first and checks the limit after, so A's refused
 * request is visible to B until A rolls it back.
 */
public class SpuriousOom {
    public static void main(String[] args) throws Exception {
        int seconds = Integer.getInteger("seconds", 5);
        boolean child = Boolean.getBoolean("child");
        try (RootAllocator root = new RootAllocator(1000)) {
            BufferAllocator alloc = child ? root.newChildAllocator("c", 0, 1000) : root;
            ArrowBuf held = alloc.buffer(100);
            AtomicLong refused = new AtomicLong(), spurious = new AtomicLong(), fitOk = new AtomicLong();
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            Thread a = new Thread(() -> {
                while (System.nanoTime() < end) {
                    try { alloc.buffer(1000).close(); } catch (OutOfMemoryException e) { refused.incrementAndGet(); }
                }
            });
            Thread[] bs = new Thread[3];
            for (int i = 0; i < bs.length; i++) {
                bs[i] = new Thread(() -> {
                    while (System.nanoTime() < end) {
                        try { alloc.buffer(64).close(); fitOk.incrementAndGet(); } catch (OutOfMemoryException e) { spurious.incrementAndGet(); }
                    }
                });
            }
            a.start(); for (Thread t : bs) t.start();
            a.join(); for (Thread t : bs) t.join();
            held.close();
            System.out.println("RESULT legitimateRefusals=" + refused + " fitAllocationsOk=" + fitOk + " SPURIOUS_OOM_for_64B_with_800B_headroom=" + spurious);
        }
    }
}
