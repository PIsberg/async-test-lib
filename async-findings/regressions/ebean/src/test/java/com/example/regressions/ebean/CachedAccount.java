package com.example.regressions.ebean;

import io.ebean.annotation.Cache;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

/** An account held in Ebean's L2 bean cache ({@code @Cache}). Enhanced at build time by ebean-maven-plugin. */
@Cache
@Entity
public class CachedAccount implements Account {
    @Id
    long id;
    long balance;
    @Version
    long version;

    public CachedAccount() {
    }

    public CachedAccount(long id) {
        this.id = id;
    }

    @Override
    public long getBalance() {
        return balance;
    }

    @Override
    public void setBalance(long balance) {
        this.balance = balance;
    }
}
