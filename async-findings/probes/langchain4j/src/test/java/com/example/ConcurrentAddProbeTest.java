package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Sixteen threads add 20 messages each to one MessageWindowChatMemory (default in-memory store, window larger than
 * everything added). Every round should end with all 320 messages.
 */
class ConcurrentAddProbeTest {
    static final int THREADS = 16;
    static final int PER_THREAD = 20;
    static volatile MessageWindowChatMemory memory;
    static final AtomicInteger next = new AtomicInteger();
    static final LongAdder rounds = new LongAdder();
    static final LongAdder roundsWithLoss = new LongAdder();
    static final LongAdder lost = new LongAdder();

    @BeforeEachInvocation
    void freshMemory() {
        memory = MessageWindowChatMemory.withMaxMessages(10_000);
    }

    @AsyncTest(threads = THREADS, invocations = 100, timeoutMs = 300_000, useVirtualThreads = false)
    void add() {
        for (int i = 0; i < PER_THREAD; i++) {
            memory.add(UserMessage.from("m" + next.incrementAndGet()));
        }
    }

    @AfterEachInvocation
    void allKept() {
        int missing = THREADS * PER_THREAD - memory.messages().size();
        rounds.increment();
        if (missing > 0) {
            roundsWithLoss.increment();
            lost.add(missing);
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + rounds.sum() + " rounds that lost messages=" + roundsWithLoss.sum() + " messages lost="
                + lost.sum() + " of " + rounds.sum() * THREADS * PER_THREAD);
        assertEquals(0, lost.sum(), "messages added and not in the memory afterwards");
    }
}
