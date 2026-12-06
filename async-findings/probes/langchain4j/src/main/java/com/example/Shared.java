package com.example;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Many threads talk in ONE conversation id. Afterwards the memory must hold one user and one AI message per call,
 * alternating, and every reply must echo its own request. {@code -Dthreads=16 -Drounds=200}
 */
public final class Shared {
    public interface Assistant {
        String chat(@MemoryId int id, @dev.langchain4j.service.UserMessage String message);
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), rounds = Integer.getInteger("rounds", 200);
        var memory = MessageWindowChatMemory.withMaxMessages(100_000);
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                var last = request.messages().get(request.messages().size() - 1);
                String text = last instanceof dev.langchain4j.data.message.UserMessage u ? u.singleText() : "?";
                return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
            }
        };
        dev.langchain4j.memory.ChatMemory shared = Boolean.getBoolean("lock") ? new dev.langchain4j.memory.ChatMemory() {
            public Object id() { return memory.id(); }
            public void add(dev.langchain4j.data.message.ChatMessage m) { synchronized (memory) { memory.add(m); } }
            public java.util.List<dev.langchain4j.data.message.ChatMessage> messages() { synchronized (memory) { return memory.messages(); } }
            public void clear() { synchronized (memory) { memory.clear(); } }
        } : memory;
        var assistant = AiServices.builder(Assistant.class).chatModel(model).chatMemoryProvider(id -> shared).build();
        var mismatched = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < rounds; i++) {
                        String msg = "m" + id + "-" + i;
                        if (!msg.equals(assistant.chat(0, msg))) mismatched.increment();
                    }
                } catch (Throwable e) {
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                } finally {
                    done.countDown();
                }
            });
        }
        done.await(300, TimeUnit.SECONDS);
        var messages = memory.messages();
        int notAlternating = 0;
        for (int i = 1; i < messages.size(); i++) if (messages.get(i).type() == messages.get(i - 1).type()) notAlternating++;
        long users = messages.stream().filter(m -> m.type() == ChatMessageType.USER).count();
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + rounds + " calls in one conversation: memory holds " + messages.size() + " messages (" + users + " user) for " + (long) threads * rounds
                + " calls, adjacent messages of the same kind " + notAlternating + ", replies for another request " + mismatched + ", exceptions " + err);
        System.exit(0);
    }
}
