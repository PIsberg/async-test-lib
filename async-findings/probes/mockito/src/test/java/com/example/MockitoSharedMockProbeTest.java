package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import se.deversity.asynctest.AsyncTest;

/** One shared mock stubbed before the threads start: every call is answered, and every call is recorded exactly once. */
class MockitoSharedMockProbeTest {
    interface Svc { int twice(int x); String name(); void ping(String s); }

    Svc svc;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        svc = mock(Svc.class);
        when(svc.twice(anyInt())).thenAnswer(i -> i.<Integer>getArgument(0) * 2);
        when(svc.name()).thenReturn("svc");
    }

    @AfterEach
    void check() {
        int n = bodies.get();
        System.out.println("PROBE bodies=" + n + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a call threw");
        assertEquals(0, wrong.get(), "a stubbed answer was wrong");
        try {
            verify(svc, times(n)).twice(anyInt());
            verify(svc, times(n)).name();
            ArgumentCaptor<String> cap = ArgumentCaptor.forClass(String.class);
            verify(svc, times(n)).ping(cap.capture());
            assertEquals(n, cap.getAllValues().size(), "captured argument count");
            assertEquals(n, cap.getAllValues().stream().distinct().count(), "each ping argument captured once");
        } catch (AssertionError e) {
            throw e;
        }
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            if (svc.twice(n) != n * 2) wrong.incrementAndGet();
            if (!"svc".equals(svc.name())) wrong.incrementAndGet();
            svc.ping("p" + n);
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
