package com.example;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** Eight workers add one message each to one shared MessageWindowChatMemory per round. No assertion; losses counted. */
class SharedMemoryTest {
    static final AtomicLong lost = new AtomicLong();
    static final AtomicLong rounds = new AtomicLong();
    private volatile MessageWindowChatMemory memory;

    @BeforeEachInvocation
    void fresh() {
        memory = MessageWindowChatMemory.withMaxMessages(1000);
    }

    @AsyncTest(threads = 8, invocations = 1000, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void add() {
        memory.add(UserMessage.from("u"));
        memory.add(AiMessage.from("a"));
    }

    @org.junit.jupiter.api.AfterEach
    void count() {
        if (memory != null) { rounds.incrementAndGet(); lost.addAndGet(16 - memory.messages().size()); }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT rounds checked=" + rounds + " messages lost in those=" + lost);
    }
}
