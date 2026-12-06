package com.example;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Two shared components used by many threads: a MessageWindowChatMemory (window 20, one conversation) and an
 * InMemoryEmbeddingStore (adds while searching). Window never exceeds 20, no exception, store holds every added entry.
 * {@code -Dthreads=16 -Dper=2000}
 */
public final class Memory {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 2000);
        var memory = MessageWindowChatMemory.withMaxMessages(20);
        var store = new InMemoryEmbeddingStore<TextSegment>();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var overWindow = new LongAdder();
        var nulls = new LongAdder();
        var found = new LongAdder();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        memory.add(id % 2 == 0 ? UserMessage.from("u" + id + "-" + i) : AiMessage.from("a" + id + "-" + i));
                        var seen = memory.messages();
                        if (seen.size() > 20) overWindow.increment();
                        for (ChatMessage m : seen) if (m == null) nulls.increment();
                        store.add(Embedding.from(new float[] {id, i, 1f}), TextSegment.from("t" + id + "-" + i));
                        if (i % 50 == 0) {
                            var r = store.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[] {id, i, 1f})).maxResults(3).build());
                            found.add(r.matches().size());
                        }
                    }
                } catch (Throwable e) {
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                } finally {
                    done.countDown();
                }
            });
        }
        done.await(300, TimeUnit.SECONDS);
        var all = store.search(EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(new float[] {0, 0, 1f})).maxResults(Integer.MAX_VALUE).build()).matches().size();
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + per + ": window size now " + memory.messages().size() + ", reads over the window " + overWindow + ", null messages " + nulls
                + ", store holds " + all + " of " + (long) threads * per + ", searches returned " + found + " matches, exceptions " + err);
        System.exit(0);
    }
}
