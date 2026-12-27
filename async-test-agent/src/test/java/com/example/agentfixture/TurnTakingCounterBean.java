package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Updates an atomic with a get and then a set, in pieces of work that wait for each other and in
 * pieces that do not (#2300).
 */
public class TurnTakingCounterBean {

    /** How one piece of work updates. */
    public enum Update { PLAIN, BOUNDED, REFERENCE }

    private final AtomicInteger count = new AtomicInteger();
    private final AtomicReference<List<String>> names = new AtomicReference<>(List.of());

    private void update(Update how) {
        switch (how) {
            case PLAIN -> count.set(count.get() + 1);
            case BOUNDED -> {
                if (count.get() < 10) {
                    count.set(count.get() + 1);
                }
            }
            case REFERENCE -> {
                List<String> next = new ArrayList<>(names.get());
                next.add("one more");
                names.set(next);
            }
        }
    }

    /** Correct: no task is submitted before the one before it has ended. */
    public int tasksInTurn(ExecutorService pool, Update how, Runnable inEach) throws Exception {
        for (int i = 0; i < 4; i++) {
            pool.submit(() -> {
                inEach.run();
                update(how);
            }).get();
        }
        return made();
    }

    /** Correct: each thread is joined before the next is started. */
    public int threadsInTurn(Update how) throws InterruptedException {
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> update(how));
            thread.start();
            thread.join();
        }
        return made();
    }

    /** Broken: both tasks are under way together, whatever {@code before} and {@code after} make of it. */
    public int tasksTogether(ExecutorService pool, Update how, Runnable before, Runnable after) throws Exception {
        List<Future<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            tasks.add(pool.submit(() -> {
                before.run();
                update(how);
                after.run();
            }));
        }
        for (Future<?> task : tasks) {
            task.get();
        }
        return made();
    }

    /** Broken: the value stored was read before the task whose update it overwrites. */
    public int readBeforeTheTask(ExecutorService pool) throws Exception {
        int seen = count.get();
        pool.submit(() -> update(Update.PLAIN)).get();
        count.set(seen + 1);
        return made();
    }

    private int made() {
        return count.get() + names.get().size();
    }
}
