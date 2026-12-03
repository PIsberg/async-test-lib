package com.example.agentfixture;

import java.util.concurrent.locks.ReentrantLock;

/** Declares the lock its subclass's helpers run under, as Druid's abstract data source does (#1723). */
public class LockGuardedPoolBase {

    protected final ReentrantLock lock = new ReentrantLock();

    protected final ReentrantLock otherLock = new ReentrantLock();
}
