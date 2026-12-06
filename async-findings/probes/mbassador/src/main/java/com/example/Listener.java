package com.example;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import net.engio.mbassy.listener.Handler;

/** One listener class, so all instances share one subscription. Weak references, the library default. */
public class Listener {
    public final String name;
    public final List<String> received = new CopyOnWriteArrayList<>();
    private final Consumer<String> then;

    public Listener(String name, Consumer<String> then) {
        this.name = name;
        this.then = then;
    }

    @Handler
    public void on(String message) {
        received.add(message);
        then.accept(message);
    }
}
