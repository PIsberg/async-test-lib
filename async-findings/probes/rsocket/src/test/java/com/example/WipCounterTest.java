package com.example;

import static org.junit.jupiter.api.Assertions.*;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** A correct class: {@code total} is only touched by the thread draining. Any report here is a false one. */
class WipCounterTest {
    static final WipCounter counter = new WipCounter();

    @AsyncTest(threads = 8, invocations = 200, detectAll = true)
    void add() {
        for (int i = 0; i < 20; i++) counter.add(i);
    }

    @AfterAll
    static void exclusive() {
        System.out.println("WIP drain overlaps=" + counter.overlaps);
        assertEquals(0, counter.overlaps.get());
    }
}
