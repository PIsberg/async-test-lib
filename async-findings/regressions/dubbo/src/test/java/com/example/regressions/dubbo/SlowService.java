package com.example.regressions.dubbo;

/** Provider side of {@link Slow}. */
public class SlowService implements Slow {

    /** One permit each time a {@code "hold"} call reaches the provider, so its slot is taken. */
    static final java.util.concurrent.Semaphore HOLDING = new java.util.concurrent.Semaphore(0);

    @Override
    public String slow(String name, long ms) {
        if ("hold".equals(name)) {
            HOLDING.release();
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "slow:" + name;
    }
}
