package com.example.agentfixture;

import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.TimeUnit;

/** Hands work and values over through JDK types that narrow what a method of their supertype takes or returns. */
public class NarrowedCallsBean {

    /** What everybody updates. */
    public static final class Box {
        private int value;
    }

    /** A box that is due at once. */
    public static final class Parcel implements Delayed {
        private final Box box = new Box();

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }

    /** How a task goes into the pool. */
    public enum Submit {
        CALLABLE, RUNNABLE, RUNNABLE_AND_RESULT
    }

    private final Box box = new Box();

    private ForkJoinTask<?> submit(ForkJoinPool pool, Submit how, Runnable first) {
        return switch (how) {
            case CALLABLE -> pool.submit(() -> {
                first.run();
                return ++box.value;
            });
            case RUNNABLE -> pool.submit(() -> {
                first.run();
                box.value++;
            });
            case RUNNABLE_AND_RESULT -> pool.submit(() -> {
                first.run();
                box.value++;
            }, 1);
        };
    }

    /** Updates before the submit, in the task and once it is done. */
    public int updateOnBothSides(ForkJoinPool pool, Submit how) throws Exception {
        box.value++;
        submit(pool, how, () -> { }).get();
        return ++box.value;
    }

    /** Updates in the task and beside it. */
    public int updateBeside(ForkJoinPool pool, Submit how, Runnable meet) throws Exception {
        ForkJoinTask<?> task = submit(pool, how, meet);
        meet.run();
        box.value++;
        task.get();
        return 1;
    }

    /** How a parcel goes into the queue and comes out of it. */
    public enum Through {
        PUT_TAKE, OFFER_POLL, ADD_TIMED_POLL, TIMED_OFFER_REMOVE, PUT_PEEK, REFERENCES
    }

    /** What takes a parcel. */
    private interface Taking {
        Parcel take() throws InterruptedException;
    }

    /** What sends a parcel. */
    private interface Sending {
        void send(Parcel parcel);
    }

    /** Fills a parcel and sends it. */
    public int send(DelayQueue<Parcel> queue, Through how) {
        Parcel parcel = new Parcel();
        parcel.box.value++;
        switch (how) {
            case PUT_TAKE, PUT_PEEK -> queue.put(parcel);
            case OFFER_POLL -> queue.offer(parcel);
            case ADD_TIMED_POLL -> queue.add(parcel);
            case TIMED_OFFER_REMOVE -> queue.offer(parcel, 1, TimeUnit.SECONDS);
            case REFERENCES -> {
                Sending put = queue::put;
                put.send(parcel);
            }
        }
        return 1;
    }

    /** Updates what the parcel that comes out has in it. */
    public int receive(DelayQueue<Parcel> queue, Through how) throws InterruptedException {
        Parcel parcel = null;
        while (parcel == null) {
            switch (how) {
                case PUT_TAKE -> parcel = queue.take();
                case OFFER_POLL -> parcel = queue.poll();
                case ADD_TIMED_POLL -> parcel = queue.poll(1, TimeUnit.SECONDS);
                case TIMED_OFFER_REMOVE -> parcel = queue.isEmpty() ? null : queue.remove();
                case PUT_PEEK -> parcel = queue.peek();
                case REFERENCES -> {
                    Taking take = queue::take;
                    parcel = take.take();
                }
            }
        }
        return ++parcel.box.value;
    }

    /** Sends a parcel and goes on filling it. */
    public int sendAndGoOn(DelayQueue<Parcel> queue, Runnable meet) {
        Parcel parcel = new Parcel();
        queue.put(parcel);
        meet.run();
        return ++parcel.box.value;
    }

    /** Updates what comes out, beside the sender. */
    public int receiveBeside(DelayQueue<Parcel> queue, Runnable meet) throws InterruptedException {
        Parcel parcel = queue.take();
        meet.run();
        return ++parcel.box.value;
    }
}
