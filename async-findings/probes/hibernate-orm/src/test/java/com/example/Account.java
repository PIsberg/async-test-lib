package com.example;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Version;

@Entity
public class Account {
    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "ids")
    @SequenceGenerator(name = "ids", sequenceName = "account_ids", allocationSize = 5)
    Long id;
    @Version
    int version;
    String owner;
    int balance;

    protected Account() {
    }

    Account(String owner) {
        this.owner = owner;
    }
}
