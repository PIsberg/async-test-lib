package com.example.agentfixture;

/** Objects that never leave the thread that made them (#1595). */
public final class ConfinedChurn {

    /** A plain holder, written and read once, then dropped. */
    public static final class Holder {
        public int value;
    }

    private ConfinedChurn() {
    }

    /** {@return a sum over {@code n} short-lived holders and builders, none of them shared} */
    public static long churn(int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            Holder h = new Holder();
            h.value = i;
            sum += h.value;
            StringBuilder sb = new StringBuilder();
            sb.append(i);
            sum += sb.length();
        }
        return sum;
    }
}
