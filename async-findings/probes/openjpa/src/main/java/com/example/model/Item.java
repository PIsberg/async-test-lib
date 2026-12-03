package com.example.model;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;

@Entity
public class Item {
    @Id
    @GeneratedValue
    private Long id;
    private int body;

    public Item() {
    }

    public Item(int body) {
        this.body = body;
    }

    public Long getId() {
        return id;
    }
}
