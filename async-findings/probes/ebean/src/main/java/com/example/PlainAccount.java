package com.example;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

/** The same account without a cache (control). */
@Entity
public class PlainAccount {
    @Id
    long id;
    long balance;
    @Version
    long version;

    public PlainAccount() {}

    public PlainAccount(long id) {
        this.id = id;
    }

    public long getBalance() {
        return balance;
    }

    public void setBalance(long balance) {
        this.balance = balance;
    }
}
