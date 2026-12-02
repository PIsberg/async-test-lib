package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One shared immutable message: its memoised size, hash and serialised form are read first-time from 6 threads. */
class ProtobufSharedMessageProbeTest {
    Struct shared;
    int wantSize;
    ByteString wantBytes;
    int wantHash;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        Struct.Builder b = Struct.newBuilder();
        for (int i = 0; i < 40; i++) {
            b.putFields("k" + i, Value.newBuilder().setListValue(ListValue.newBuilder()
                    .addValues(Value.newBuilder().setNumberValue(i)).addValues(Value.newBuilder().setStringValue("v" + i))).build());
        }
        // a reference copy built and measured on this thread, then a re-parse that has no memoised size or hash yet
        Struct reference = b.build();
        wantSize = reference.getSerializedSize();
        wantBytes = reference.toByteString();
        wantHash = reference.hashCode();
        shared = Struct.parseFrom(wantBytes);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a message operation threw");
        assertEquals(0, wrong.get(), "size, bytes, hash or equality differed from the reference");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        bodies.incrementAndGet();
        try {
            if (shared.getSerializedSize() != wantSize) wrong.incrementAndGet();
            if (shared.hashCode() != wantHash) wrong.incrementAndGet();
            if (!shared.toByteString().equals(wantBytes)) wrong.incrementAndGet();
            if (!Struct.parseFrom(shared.toByteArray()).equals(shared)) wrong.incrementAndGet();
            if (Duration.newBuilder().setSeconds(bodies.get()).build().getSerializedSize() <= 0) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
