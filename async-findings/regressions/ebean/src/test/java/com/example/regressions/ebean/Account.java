package com.example.regressions.ebean;

/** The balance both account entities share, so one workload runs on either. */
public interface Account {
    long getBalance();

    void setBalance(long balance);
}
