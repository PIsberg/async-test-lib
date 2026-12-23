package com.example.agentfixture;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Work done by a thread the body starts, or by a task it submits, that is a defect wherever it runs:
 * a thread left running, a queued element dropped unseen, a node swapped out and back.
 */
public class StartedThreadWorkBean {

    /** Holds back every thread this bean leaves running, until the test lets them go. */
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile Thread left;

    private void hold() {
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void letGo() throws InterruptedException {
        release.countDown();
        if (left != null) {
            left.join();
        }
    }

    private static void onAThread(Runnable work) throws InterruptedException {
        Thread helper = new Thread(work);
        helper.start();
        helper.join();
    }

    private static void onAPool(Runnable work) throws InterruptedException, ExecutionException {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            pool.submit(work).get();
        } finally {
            pool.shutdown();
        }
    }

    /** A thread the body starts leaves one of its own running. */
    public void aThreadLeavesAThread() throws InterruptedException {
        onAThread(this::startOne);
    }

    /** A task the body submits leaves a thread running. */
    public void aTaskLeavesAThread() throws InterruptedException, ExecutionException {
        onAPool(this::startOne);
    }

    private void startOne() {
        Thread leaked = new Thread(this::hold);
        left = leaked;
        leaked.start();
    }

    /** As {@link #aThreadLeavesAThread}, but the thread that started it waits for its end. */
    public void aThreadJoinsAThread() throws InterruptedException {
        onAThread(() -> {
            Thread child = new Thread(() -> { });
            child.start();
            try {
                child.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** As {@link #aThreadLeavesAThread}, but the thread left is a daemon by decision. */
    public void aThreadLeavesADaemon() throws InterruptedException {
        onAThread(() -> {
            Thread daemon = new Thread(this::hold);
            daemon.setDaemon(true);
            left = daemon;
            daemon.start();
        });
    }

    /** The thread left inherited its flag from one that is a daemon by decision, in a test or not. */
    public void aDaemonLeavesAThread() throws InterruptedException {
        Thread daemon = new Thread(this::startOne);
        daemon.setDaemon(true);
        daemon.start();
        daemon.join();
    }

    /** As {@link #aDaemonLeavesAThread}, from a virtual thread. */
    public void aVirtualThreadLeavesAThread() throws InterruptedException {
        Thread virtual = Thread.ofVirtual().unstarted(this::startOne);
        virtual.start();
        virtual.join();
    }

    /** The JDK makes the pool's thread here, and nobody decides its flag. */
    public void aPlainPoolThreadLeavesAThread() throws InterruptedException, ExecutionException {
        ExecutorService pool = Executors.newFixedThreadPool(1, Thread.ofPlatform().factory());
        try {
            pool.submit(this::startOne).get();
        } finally {
            pool.shutdown();
        }
    }

    /** A producer that puts faster than anybody takes fills a bounded queue, which is what bounds it. */
    public void aThreadFillsAQueue() throws InterruptedException {
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(1);
        onAThread(() -> {
            try {
                queue.put("first");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** One stage function checks the queue and relies on it after another thread took the head. */
    public void aStageActsOnAnOvertakenCheck() throws InterruptedException, ExecutionException {
        Queue<String> queue = new ConcurrentLinkedQueue<>(List.of("first", "second"));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            CompletableFuture.completedFuture(queue).thenAcceptAsync(q -> {
                if (!q.isEmpty()) {
                    takeOnAnotherThread(q);
                    q.remove();
                }
            }, pool).get();
        } finally {
            pool.shutdown();
        }
    }

    /** As {@link #aStageActsOnAnOvertakenCheck}, with another function run inline between the check and the act. */
    public void aStageActsOnACheckMadeBeforeAnInlineStage() throws InterruptedException, ExecutionException {
        Queue<String> queue = new ConcurrentLinkedQueue<>(List.of("first", "second"));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            CompletableFuture.completedFuture(queue).thenAcceptAsync(q -> {
                if (!q.isEmpty()) {
                    CompletableFuture<String> inline = new CompletableFuture<>();
                    inline.thenAccept("done"::equals);
                    inline.complete("done");
                    takeOnAnotherThread(q);
                    q.remove();
                }
            }, pool).get();
        } finally {
            pool.shutdown();
        }
    }

    /** One stage function looks at the queue, and a later one on the same thread takes what is there. */
    public void aStageActsAfterAnothersCheck() throws InterruptedException, ExecutionException {
        Queue<String> queue = new ConcurrentLinkedQueue<>(List.of("first", "second"));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            CompletableFuture<Queue<String>> ready = CompletableFuture.completedFuture(queue);
            ready.thenApplyAsync(Queue::isEmpty, pool).get();
            ready.thenAcceptAsync(q -> {
                if (!q.isEmpty()) {
                    return;
                }
            }, pool).get();
            takeOnAnotherThread(queue);
            ready.thenAcceptAsync(Queue::remove, pool).get();
        } finally {
            pool.shutdown();
        }
    }

    private static void takeOnAnotherThread(Queue<String> queue) {
        try {
            onAThread(queue::poll);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A full queue refuses the element, and nobody looks. */
    public void aThreadDropsAnElement() throws InterruptedException {
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(1);
        queue.add("first");
        onAThread(() -> {
            queue.offer("second");
        });
    }

    /** A queue with room takes the element, and the thread looks. */
    public boolean aThreadChecksItsOffer() throws InterruptedException {
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(64);
        AtomicReference<Boolean> taken = new AtomicReference<>();
        onAThread(() -> {
            if (queue.offer("first")) {
                taken.set(Boolean.TRUE);
            }
        });
        return Boolean.TRUE.equals(taken.get());
    }

    /** The body's swap wins although another thread took the node out and put it back over another. */
    public boolean aThreadSwapsOutAndBack() throws InterruptedException {
        AbaStackBean.Node a = new AbaStackBean.Node("A");
        AbaStackBean.Node b = new AbaStackBean.Node("B");
        AbaStackBean stack = new AbaStackBean(a);
        AbaStackBean.Node seen = stack.read();
        onAThread(() -> {
            stack.swap(a, b);
            a.pushOver(b);
            stack.swap(b, a);
        });
        return stack.swap(seen, new AbaStackBean.Node("C"));
    }

    /** One task reads and never swaps; a later one on its thread swaps what the body read afterwards (#2280). */
    public boolean aTaskSwapsWhatTheBodyRead() throws InterruptedException, ExecutionException {
        AbaStackBean.Node a = new AbaStackBean.Node("A");
        AbaStackBean.Node b = new AbaStackBean.Node("B");
        AbaStackBean stack = new AbaStackBean(a);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            pool.submit(stack::read).get();
            stack.swap(a, b);
            a.pushOver(b);
            stack.swap(b, a);
            AbaStackBean.Node now = stack.read();
            return pool.submit(() -> stack.swap(now, new AbaStackBean.Node("C"))).get();
        } finally {
            pool.shutdown();
        }
    }

    /** One task reads, waits while the body swaps the node out and back, and swaps what it read. */
    public boolean aTaskSwapsWhatItRead() throws InterruptedException, ExecutionException {
        AbaStackBean.Node a = new AbaStackBean.Node("A");
        AbaStackBean.Node b = new AbaStackBean.Node("B");
        AbaStackBean stack = new AbaStackBean(a);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch back = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> swapped = pool.submit(() -> {
                AbaStackBean.Node seen = stack.read();
                read.countDown();
                back.await();
                return stack.swap(seen, new AbaStackBean.Node("C"));
            });
            read.await();
            stack.swap(a, b);
            a.pushOver(b);
            stack.swap(b, a);
            back.countDown();
            return swapped.get();
        } finally {
            pool.shutdown();
        }
    }

    /** One stage function reads, runs another inline, and swaps what it read after it left and came back. */
    public boolean aStageSwapsWhatItRead() throws InterruptedException, ExecutionException {
        AbaStackBean stack = new AbaStackBean(new AbaStackBean.Node("A"));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            return CompletableFuture.completedFuture(stack).thenApplyAsync(s -> {
                AbaStackBean.Node seen = s.read();
                CompletableFuture<String> inline = new CompletableFuture<>();
                inline.thenAccept(seen::equals);
                inline.complete("done");
                swapOutAndBackElsewhere(s, seen);
                return s.swap(seen, new AbaStackBean.Node("C"));
            }, pool).get();
        } finally {
            pool.shutdown();
        }
    }

    /** One stage function reads and never swaps; a later one on its thread swaps what the body read afterwards. */
    public boolean aStageSwapsWhatTheBodyRead() throws InterruptedException, ExecutionException {
        AbaStackBean.Node a = new AbaStackBean.Node("A");
        CompletableFuture<AbaStackBean> stack = CompletableFuture.completedFuture(new AbaStackBean(a));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            stack.thenApplyAsync(AbaStackBean::read, pool).get();
            swapOutAndBackElsewhere(stack.get(), a);
            AbaStackBean.Node now = stack.get().read();
            return stack.thenApplyAsync(s -> s.swap(now, new AbaStackBean.Node("C")), pool).get();
        } finally {
            pool.shutdown();
        }
    }

    /** The body reads, and a task the full pool hands back to its caller swaps on the body's own thread. */
    public boolean aCallerRunTaskSwapsWhatTheBodyRead() throws InterruptedException, ExecutionException {
        AbaStackBean stack = new AbaStackBean(new AbaStackBean.Node("A"));
        CountDownLatch busy = new CountDownLatch(1);
        ExecutorService pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadPoolExecutor.CallerRunsPolicy());
        try {
            pool.submit(() -> {
                busy.await();
                return true;
            });
            AbaStackBean.Node seen = stack.read();
            swapOutAndBackElsewhere(stack, seen);
            return pool.submit(() -> stack.swap(seen, new AbaStackBean.Node("C"))).get();
        } finally {
            busy.countDown();
            pool.shutdown();
        }
    }

    private static void swapOutAndBackElsewhere(AbaStackBean stack, AbaStackBean.Node a) {
        AbaStackBean.Node b = new AbaStackBean.Node("B");
        try {
            onAThread(() -> {
                stack.swap(a, b);
                a.pushOver(b);
                stack.swap(b, a);
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The body reads after the other thread put the node back. */
    public boolean aThreadSwapsBeforeTheRead() throws InterruptedException {
        AbaStackBean.Node a = new AbaStackBean.Node("A");
        AbaStackBean.Node b = new AbaStackBean.Node("B");
        AbaStackBean stack = new AbaStackBean(a);
        onAThread(() -> {
            stack.swap(a, b);
            a.pushOver(b);
            stack.swap(b, a);
        });
        return stack.swap(stack.read(), new AbaStackBean.Node("C"));
    }
}
