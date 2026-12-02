package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One shared Validator, bean metadata built lazily on first use from many threads: violation counts must be exact. */
class ValidatorSharedProbeTest {
    public static class A { @NotBlank public String s = ""; @Min(5) public int n = 1; }
    public static class B { @Size(min = 3) public String s = "x"; @NotBlank public String t = " "; }
    public static class C { @Min(10) public int n = 0; public List<@NotBlank String> xs = List.of("", "ok", " "); }
    public static class D { @NotBlank public String ok = "fine"; @Min(1) public int n = 3; }

    ValidatorFactory factory;
    Validator validator;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterEach
    void check() {
        factory.close();
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "validation threw");
        assertEquals(0, wrong.get(), "violation count differed from the expected one");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        bodies.incrementAndGet();
        try {
            if (validator.validate(new A()).size() != 2) wrong.incrementAndGet();
            if (validator.validate(new B()).size() != 2) wrong.incrementAndGet();
            if (validator.validate(new C()).size() != 3) wrong.incrementAndGet();
            if (validator.validate(new D()).size() != 0) wrong.incrementAndGet();
            if (validator.validateProperty(new A(), "n").size() != 1) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
