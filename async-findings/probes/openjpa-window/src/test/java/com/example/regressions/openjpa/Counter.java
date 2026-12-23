package com.example.regressions.openjpa;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Version;

/** A versioned counter, one per round. Enhanced at build time by openjpa-maven-plugin. */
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
