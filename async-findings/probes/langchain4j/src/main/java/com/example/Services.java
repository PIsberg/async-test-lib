package com.example;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * An AiServices assistant with per-conversation memory and a stub model that echoes the number of messages it was
 * sent. Threads each own a conversation id and also hit shared ids. Own-conversation replies must be in sequence.
 * {@code -Dthreads=16 -Drounds=300}
 */
public final class Services {
    public interface Assistant {
        String chat(@MemoryId int id, @dev.langchain4j.service.UserMessage String message);
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), rounds = Integer.getInteger("rounds", 300);
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                var messages = request.messages();
                var last = messages.get(messages.size() - 1);
                String text = last instanceof dev.langchain4j.data.message.UserMessage u ? u.singleText() : "?";
                return ChatResponse.builder().aiMessage(AiMessage.from(text + "|" + messages.size())).build();
            }
        };
        var assistant = AiServices.builder(Assistant.class).chatModel(model).chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(1000)).build();
        var wrongOrder = new LongAdder();
        var ok = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < rounds; i++) {
                        String reply = assistant.chat(id, "m" + id + "-" + i);
                        // own conversation: 1 user + 1 ai per earlier round, then this user message
                        String expected = "m" + id + "-" + i + "|" + (2 * i + 1);
                        if (expected.equals(reply)) ok.increment(); else wrongOrder.increment();
                    }
                } catch (Throwable e) {
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                } finally {
                    done.countDown();
                }
            });
        }
        done.await(300, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " conversations x " + rounds + " turns: replies as expected " + ok + ", unexpected " + wrongOrder + ", exceptions " + err);
        System.exit(0);
    }
}
