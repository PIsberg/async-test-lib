package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One shared ObjectMapper, first use of many types racing: every round trip must be equal and nothing may throw. */
class JacksonSharedMapperProbeTest {
    public record Point(int x, int y) {}
    public record Box(String name, List<Point> points, Map<String, Integer> tags) {}
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes({@JsonSubTypes.Type(value = Dog.class, name = "dog"), @JsonSubTypes.Type(value = Cat.class, name = "cat")})
    public interface Animal {}
    public record Dog(String name) implements Animal {}
    public record Cat(int lives) implements Animal {}
    public static class Bean { public String a; public long b; public List<String> c; }

    ObjectMapper mapper;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final AtomicInteger mismatches = new AtomicInteger();

    @BeforeEach
    void setUp() { mapper = new ObjectMapper(); }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " errors=" + errors + " mismatches=" + mismatches);
        assertEquals(0, errors.get(), "serialisation or deserialisation threw");
        assertEquals(0, mismatches.get(), "round trip changed the value");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            Box box = new Box("b" + n, List.of(new Point(n, -n)), Map.of("k", n));
            if (!box.equals(mapper.readValue(mapper.writeValueAsString(box), Box.class))) mismatches.incrementAndGet();
            Animal a = n % 2 == 0 ? new Dog("d" + n) : new Cat(n);
            if (!a.equals(mapper.readValue(mapper.writeValueAsString(a), Animal.class))) mismatches.incrementAndGet();
            Bean b = new Bean(); b.a = "a" + n; b.b = n; b.c = List.of("x", "y");
            Bean r = mapper.readValue(mapper.writeValueAsString(b), Bean.class);
            if (!b.a.equals(r.a) || b.b != r.b || !b.c.equals(r.c)) mismatches.incrementAndGet();
            if (!mapper.readTree(mapper.writeValueAsString(box)).get("name").asText().equals("b" + n)) mismatches.incrementAndGet();
        } catch (Exception e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
