package com.example;

import static org.junit.jupiter.api.Assertions.*;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** A correct class: every access to the plain fields is inside the exclusive drain. Any report here is a false one. */
class WipStoreTest {
    static final WipStore store = new WipStore();

    @AsyncTest(threads = 8, invocations = 200, detectAll = true)
    void add() {
        for (int i = 0; i < 20; i++) store.add(i);
    }

    @AfterAll
    static void exclusive() {
        System.out.println("WIP drain overlaps=" + store.overlaps);
        assertEquals(0, store.overlaps.get());
    }
}
