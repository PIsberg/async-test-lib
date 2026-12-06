package com.example;

import net.engio.mbassy.bus.MBassador;

public final class Buses {
    public static MBassador<Object> create() {
        return new MBassador<>(error -> System.out.println("RESULT publication error: " + error.getMessage()));
    }
}
