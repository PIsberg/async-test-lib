package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class GsonSharedInstanceProbeTest {
    static final class Order {
        String id;
        int quantity;
        List<String> tags;
    }

    private Gson gson;
    private Order order;
    private String expectedJson;

    @BeforeEach
    void setUp() {
        gson = new Gson();
        order = new Order();
        order.id = "A-1";
        order.quantity = 3;
        order.tags = List.of("fragile", "express");
        expectedJson = "{\"id\":\"A-1\",\"quantity\":3,\"tags\":[\"fragile\",\"express\"]}";
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void sharedGsonRoundTrips() {
        String json = gson.toJson(order);
        assertEquals(expectedJson, json, "toJson gave a different document on a shared Gson");
        Map<String, Object> parsed = gson.fromJson(json, new TypeToken<Map<String, Object>>() { }.getType());
        assertEquals(3.0, (Double) parsed.get("quantity"));
    }
}
