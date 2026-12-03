package com.example.agentfixture;

import java.util.concurrent.locks.Lock;

/** Takes its lock as a parameter, so no class here declares one: only the lock call tells (#1723). */
public class BorrowedLockPool {

    /** A pooled object. */
    public static class Parcel {
        public int uses;
    }

    private Parcel free = new Parcel();

    /** Takes the parcel under {@code lock}, uses it, and puts it back under {@code lock}. */
    public int use(Lock lock) {
        Parcel parcel;
        lock.lock();
        try {
            parcel = free;
        } finally {
            lock.unlock();
        }
        int uses = ++parcel.uses;
        lock.lock();
        try {
            free = parcel;
        } finally {
            lock.unlock();
        }
        return uses;
    }
}
