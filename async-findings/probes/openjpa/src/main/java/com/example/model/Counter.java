package com.example.model;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

@Entity
public class Counter {
    @Id
    private long id;
    @Version
    private long version;
    private long total;

    public Counter() {
    }

    public Counter(long id) {
        this.id = id;
    }

    public long getTotal() {
        return total;
    }

    public void add() {
        total++;
    }
}
