package com.example.regressions.dubbo;

/** Provider side of {@link Slow}. */
public class SlowService implements Slow {

    @Override
    public String slow(String name, long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "slow:" + name;
    }
}
