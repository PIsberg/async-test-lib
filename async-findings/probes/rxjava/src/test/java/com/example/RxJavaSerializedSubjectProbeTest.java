package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.subjects.PublishSubject;
import io.reactivex.rxjava3.subjects.Subject;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class RxJavaSerializedSubjectProbeTest {
    private Subject<Integer> subject;
    private Disposable subscription;
    private final AtomicInteger received = new AtomicInteger();
    private final AtomicInteger emitted = new AtomicInteger();

    @BeforeEach
    void setUp() {
        subject = PublishSubject.<Integer>create().toSerialized();
        subscription = subject.subscribe(v -> received.incrementAndGet());
    }

    @AfterEach
    void tearDown() {
        subject.onComplete();
        subscription.dispose();
        assertEquals(emitted.get(), received.get(), "an emitted value never reached the subscriber");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true)
    void concurrentOnNextDeliversEveryValue() {
        int n = emitted.incrementAndGet();
        subject.onNext(n);
    }
}
