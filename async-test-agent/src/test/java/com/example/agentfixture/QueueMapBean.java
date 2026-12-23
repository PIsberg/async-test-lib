package com.example.agentfixture;

import java.util.Deque;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * Per-key job queues held as the values of a {@code ConcurrentMap}, drained the common way (#2115):
 * read the queue, and when it is empty drop it with {@code remove(key, queue)}. A
 * {@code ConcurrentLinkedQueue} compares by identity, so the removal can only succeed against the
 * very queue it read, which is why it reads as a deliberate discard; but an offer landing between
 * the emptiness check and the removal leaves the map with the queue. The same queues kept with
 * {@code compute} and {@code computeIfPresent} cannot lose one.
 */
public final class QueueMapBean {

    private final ConcurrentMap<String, Queue<String>> queues = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ConcurrentLinkedQueue<String>> typed = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deque<String>> deques = new ConcurrentHashMap<>();

    /** Makes an empty queue for {@code key}. */
    public void open(String key) {
        queues.putIfAbsent(key, new ConcurrentLinkedQueue<>());
    }

    /** Offers {@code job} to the queue mapped under {@code key}, made when absent, and reads it back. */
    public void offer(String key, String job) {
        while (true) {
            Queue<String> queue = queues.computeIfAbsent(key, k -> new ConcurrentLinkedQueue<>());
            queue.offer(job);
            if (queue == queues.get(key)) {
                return;
            }
        }
    }

    /** Drops the queue under {@code key} when it is empty, running {@code window} between the check and the removal. */
    public void dropIfEmpty(String key, Runnable window) {
        Queue<String> queue = queues.get(key);
        if (queue != null && queue.isEmpty()) {
            window.run();
            queues.remove(key, queue);
        }
    }

    /** Drops the queue under {@code key} whatever it holds: a discard on purpose. */
    public void discard(String key, Runnable window) {
        Queue<String> queue = queues.get(key);
        if (queue != null) {
            window.run();
            queues.remove(key, queue);
        }
    }

    /** Offers under the entry's lock. */
    public void offerAtomically(String key, String job) {
        queues.compute(key, (k, queue) -> {
            Queue<String> q = queue != null ? queue : new ConcurrentLinkedQueue<>();
            q.offer(job);
            return q;
        });
    }

    /** Drops the queue under the entry's lock when it is empty. */
    public void dropIfEmptyAtomically(String key) {
        queues.computeIfPresent(key, (k, queue) -> queue.isEmpty() ? null : queue);
    }

    /** {@return whether {@code job} is in the queue the map holds under {@code key}} */
    public boolean holds(String key, String job) {
        Queue<String> queue = queues.get(key);
        return queue != null && queue.contains(job);
    }

    /** Offers {@code job} to the queue under {@code key}, made when absent, and never reads it back (#2101). */
    public void offerUnread(String key, String job) {
        queues.computeIfAbsent(key, k -> new ConcurrentLinkedQueue<>()).offer(job);
    }

    /**
     * {@link #dropIfEmpty}, then runs whatever the dropped queue still holds: a drainer that rechecks
     * the queue it unlinked loses nothing.
     */
    public void dropIfEmptyThenDrain(String key, Runnable window, Consumer<String> run) {
        Queue<String> queue = queues.get(key);
        if (queue != null && queue.isEmpty()) {
            window.run();
            if (queues.remove(key, queue)) {
                for (String job = queue.poll(); job != null; job = queue.poll()) {
                    run.accept(job);
                }
            }
        }
    }

    /** {@link #open} for queues held by their class, so {@code isEmpty} is called on {@code ConcurrentLinkedQueue}. */
    public void openTyped(String key) {
        typed.putIfAbsent(key, new ConcurrentLinkedQueue<>());
    }

    /** {@link #offer} on a queue held by its class. */
    public void offerTyped(String key, String job) {
        while (true) {
            ConcurrentLinkedQueue<String> queue = typed.computeIfAbsent(key, k -> new ConcurrentLinkedQueue<>());
            queue.offer(job);
            if (queue == typed.get(key)) {
                return;
            }
        }
    }

    /** {@link #dropIfEmpty} with the check called on {@code ConcurrentLinkedQueue.isEmpty}. */
    public void dropTypedIfEmpty(String key, Runnable window) {
        ConcurrentLinkedQueue<String> queue = typed.get(key);
        if (queue != null && queue.isEmpty()) {
            window.run();
            typed.remove(key, queue);
        }
    }

    /** {@link #open} for deques, so {@code isEmpty} is called on {@code Deque}. */
    public void openDeque(String key) {
        deques.putIfAbsent(key, new ConcurrentLinkedDeque<>());
    }

    /** {@link #offer} to a deque. */
    public void offerDeque(String key, String job) {
        while (true) {
            Deque<String> deque = deques.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
            deque.offer(job);
            if (deque == deques.get(key)) {
                return;
            }
        }
    }

    /** {@link #dropIfEmpty} with the check called on {@code Deque.isEmpty}. */
    public void dropDequeIfEmpty(String key, Runnable window) {
        Deque<String> deque = deques.get(key);
        if (deque != null && deque.isEmpty()) {
            window.run();
            deques.remove(key, deque);
        }
    }
}
