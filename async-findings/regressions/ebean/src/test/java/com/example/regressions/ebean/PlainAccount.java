package com.example.regressions.ebean;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

/** The same account without the bean cache. Enhanced at build time by ebean-maven-plugin. */
@Entity
public class PlainAccount implements Account {
    @Id
    long id;
    long balance;
    @Version
    long version;

    public PlainAccount() {
    }

    public PlainAccount(long id) {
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
