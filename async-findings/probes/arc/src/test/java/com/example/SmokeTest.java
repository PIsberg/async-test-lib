package com.example;

import io.quarkus.arc.Arc;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SmokeTest {
    @Test void boots() throws Exception {
        Boot.start();
        var h = Arc.container().instance(Beans.App.class);
        assertEquals(1, h.get().hello());
        assertEquals(1, Beans.appCreated.get());
        Arc.shutdown();
    }
}
