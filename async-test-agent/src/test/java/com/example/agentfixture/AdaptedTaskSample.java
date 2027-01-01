package com.example.agentfixture;

import java.util.concurrent.FutureTask;

/** Tasks given to a {@code FutureTask} with a value, with one and two slot values on the stack beneath the call. */
public final class AdaptedTaskSample {

    /** A {@code FutureTask} whose superclass call hands the task over. */
    public static final class Named extends FutureTask<String> {

        private final String name;

        public Named(String name, Runnable task) {
            super(task, name + "!");
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private AdaptedTaskSample() {
    }

    public static String runs(Runnable task, String value) throws Exception {
        FutureTask<String> adapted = new FutureTask<>(task, value);
        adapted.run();
        return adapted.get();
    }

    public static String runsNamed(Runnable task) throws Exception {
        Named named = new Named("named", task);
        named.run();
        return named.get();
    }

    /** The call is made with a {@code long} and a reference under its operands. */
    public static String runsUnderOthers(long count, Runnable task, boolean first) throws Exception {
        return String.format("%d %s", count, taken(new FutureTask<>(task, first ? "first" : "second")));
    }

    private static String taken(FutureTask<String> task) throws Exception {
        task.run();
        return task.get();
    }
}
