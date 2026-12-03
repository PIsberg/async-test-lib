package com.example;

import io.ebean.annotation.Cache;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

/** An account held in the L2 bean cache. */
@Cache
@Entity
public class CachedAccount {
    @Id
    long id;
    long balance;
    @Version
    long version;

    /** Run by whichever thread has just loaded an account from the database. */
    static volatile Runnable onLoad = () -> {};

    public CachedAccount() {}

    public CachedAccount(long id) {
        this.id = id;
    }

    public long getBalance() {
        return balance;
    }

    public void setBalance(long balance) {
        this.balance = balance;
    }
}
