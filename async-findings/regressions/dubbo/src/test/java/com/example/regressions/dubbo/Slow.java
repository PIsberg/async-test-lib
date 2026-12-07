package com.example.regressions.dubbo;

/** The remote service: a call that holds its consumer's actives slot for {@code ms}. */
public interface Slow {

    String slow(String name, long ms);
}
