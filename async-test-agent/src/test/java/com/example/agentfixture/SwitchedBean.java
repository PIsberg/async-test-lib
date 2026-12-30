package com.example.agentfixture;

/** A counter woven, given its own bytes back, and woven again by {@code UninstrumentedRoundsWeavingTest}. */
public final class SwitchedBean {

    private int count;

    public void bump() {
        count++;
    }

    public int count() {
        return count;
    }

    /** Not loaded before something uses it, which the test does while the agent's code is out. */
    public static final class LoadedLate {

        private int count;

        public void bump() {
            count++;
        }

        public int count() {
            return count;
        }
    }
}
