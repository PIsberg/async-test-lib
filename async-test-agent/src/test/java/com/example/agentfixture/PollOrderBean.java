package com.example.agentfixture;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Phaser;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicStampedReference;

/**
 * A plain field one thread writes and another updates once a poll told it that the first is through. Woven by
 * the e2e test that drives it, so every poll below goes through the agent's hook.
 */
public class PollOrderBean {

    /** The plain field the helper writes and the caller updates. */
    public static final class Box {
        int value;
    }

    /** What the helper does once it has written, and the poll that finds it. */
    public enum Poll {
        LATCH_COUNT, PHASE, PHASER_TERMINATED, MAP_CONTAINS_KEY, SET_CONTAINS, LIST_CONTAINS, STAMP, MARK,
        MARKED_PAIR, MARKED_REFERENCE, MARKED_SWAP, THREAD_STATE, CONVERTED_STAGE, MINIMAL_STAGE
    }

    /** One way to say it. */
    private abstract static class Signal {

        /** Called by the helper after it wrote. */
        abstract void tell();

        /** Asked by the caller. */
        abstract boolean told(Thread helper);
    }

    private final Box box = new Box();

    /** Writes on a thread that then tells, polls in the given way until it is told, and updates. */
    public int updateAfterPolling(Poll how) throws InterruptedException {
        Signal signal = signal(how);
        Thread helper = new Thread(() -> {
            box.value = 7;
            signal.tell();
        });
        helper.start();
        while (!signal.told(helper)) {
            Thread.sleep(1);
        }
        return ++box.value;
    }

    /**
     * Polls in the given way while there is nothing to be told yet, and updates after the helper wrote and told all
     * the same; {@code -1} when the poll was told too early.
     */
    public int updateAfterPollingTooEarly(Poll how, Runnable polled, Runnable waitForThePoll, Runnable told,
                                          Runnable waitUntilTold) {
        Signal signal = signal(how);
        Thread helper = new Thread(() -> {
            waitForThePoll.run();
            box.value = 7;
            signal.tell();
            told.run();
        });
        helper.start();
        boolean early = !signal.told(helper);
        polled.run();
        waitUntilTold.run();
        int updated = ++box.value;
        return early ? updated : -1;
    }

    private static Signal signal(Poll how) {
        return switch (how) {
            case LATCH_COUNT -> new Signal() {
                private final CountDownLatch latch = new CountDownLatch(1);

                @Override
                void tell() {
                    latch.countDown();
                }

                @Override
                boolean told(Thread helper) {
                    return latch.getCount() == 0;
                }
            };
            case PHASE, PHASER_TERMINATED -> new Signal() {
                private final Phaser phaser = new Phaser(1);

                @Override
                void tell() {
                    if (how == Poll.PHASE) {
                        phaser.arrive();
                        phaser.arrive();
                    } else {
                        phaser.arriveAndDeregister();
                    }
                }

                @Override
                boolean told(Thread helper) {
                    return how == Poll.PHASE ? phaser.getPhase() >= 1 : phaser.isTerminated();
                }
            };
            case MAP_CONTAINS_KEY, SET_CONTAINS, LIST_CONTAINS -> containing(how);
            case STAMP -> new Signal() {
                private final AtomicStampedReference<Object> stamped = new AtomicStampedReference<>("it", 0);

                @Override
                void tell() {
                    stamped.set(stamped.getReference(), 1);
                }

                @Override
                boolean told(Thread helper) {
                    return stamped.getStamp() == 1;
                }
            };
            case MARK, MARKED_PAIR, MARKED_REFERENCE, MARKED_SWAP -> marking(how);
            case THREAD_STATE -> new Signal() {
                @Override
                void tell() {
                    // Its end says so.
                }

                @Override
                boolean told(Thread helper) {
                    return helper.getState() == Thread.State.TERMINATED;
                }
            };
            case CONVERTED_STAGE, MINIMAL_STAGE -> new Signal() {
                private final CompletableFuture<Object> root = new CompletableFuture<>();
                private final CompletableFuture<?> seen = how == Poll.MINIMAL_STAGE
                        ? root.minimalCompletionStage().toCompletableFuture()
                        : CompletableFuture.completedStage("at once").runAfterBoth(root, () -> { })
                                .toCompletableFuture();

                @Override
                void tell() {
                    root.complete("done");
                }

                @Override
                boolean told(Thread helper) {
                    return seen.isDone();
                }
            };
        };
    }

    private static Signal containing(Poll how) {
        Object key = new Box(); // a class of the program's own, which no other code shares
        return new Signal() {
            private final Map<String, Object> map = new ConcurrentHashMap<>();
            private final Set<Object> set = ConcurrentHashMap.newKeySet();
            private final List<Object> list = new CopyOnWriteArrayList<>();

            @Override
            void tell() {
                switch (how) {
                    case MAP_CONTAINS_KEY -> map.put("written", "yes");
                    case SET_CONTAINS -> set.add(key);
                    default -> list.add(key);
                }
            }

            @Override
            boolean told(Thread helper) {
                return switch (how) {
                    case MAP_CONTAINS_KEY -> map.containsKey("writ".concat("ten")); // equal, not the same
                    case SET_CONTAINS -> set.contains(key);
                    default -> list.contains(key);
                };
            }
        };
    }

    private static Signal marking(Poll how) {
        Object node = new Object();
        return new Signal() {
            private final AtomicMarkableReference<Object> marked =
                    new AtomicMarkableReference<>(how == Poll.MARK ? node : null, false);

            @Override
            void tell() {
                switch (how) {
                    case MARK -> marked.attemptMark(node, true);
                    case MARKED_SWAP -> marked.compareAndSet(null, node, false, true);
                    default -> marked.set(node, true);
                }
            }

            @Override
            boolean told(Thread helper) {
                return switch (how) {
                    case MARK -> marked.isMarked();
                    case MARKED_PAIR -> marked.get(new boolean[1]) != null;
                    default -> marked.getReference() != null;
                };
            }
        };
    }
}
