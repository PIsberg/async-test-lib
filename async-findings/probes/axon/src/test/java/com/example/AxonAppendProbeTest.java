package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.axonframework.eventsourcing.eventstore.AppendCondition;
import org.axonframework.eventsourcing.eventstore.ConsistencyMarker;
import org.axonframework.eventsourcing.eventstore.GenericTaggedEventMessage;
import org.axonframework.eventsourcing.eventstore.SourcingCondition;
import org.axonframework.eventsourcing.eventstore.TaggedEventMessage;
import org.axonframework.eventsourcing.eventstore.inmemory.InMemoryEventStorageEngine;
import org.axonframework.messaging.core.MessageStream;
import org.axonframework.messaging.core.MessageType;
import org.axonframework.messaging.eventhandling.EventMessage;
import org.axonframework.messaging.eventhandling.GenericEventMessage;
import org.axonframework.messaging.eventstreaming.EventCriteria;
import org.axonframework.messaging.eventstreaming.Tag;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Optimistic appends: read an account's events and marker, append "balance + 1" on condition that
 * nothing changed. Of the callers that read the same state, at most one commits, and every committed
 * event is found afterwards.
 */
class AxonAppendProbeTest {
    static final int THREADS = 8;
    final InMemoryEventStorageEngine engine = new InMemoryEventStorageEngine();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger committed = new AtomicInteger();
    final AtomicInteger rejected = new AtomicInteger();
    final Map<String, List<Integer>> written = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    record State(List<Integer> values, ConsistencyMarker marker) { }

    State read(String account) {
        var stream = engine.source(SourcingCondition.conditionFor(EventCriteria.havingTags(Tag.of("account", account))), null);
        List<Integer> values = new ArrayList<>();
        ConsistencyMarker marker = null;
        for (var next = stream.next(); next.isPresent(); next = stream.next()) {
            var entry = next.get();
            ConsistencyMarker m = entry.getResource(ConsistencyMarker.RESOURCE_KEY);
            if (m != null) marker = m;
            else values.add((Integer) entry.message().payload());
        }
        stream.close();
        return new State(values, marker);
    }

    @AfterEach
    void check() {
        int lost = 0, doubled = 0, total = 0;
        for (var e : written.entrySet()) {
            List<Integer> stored = read(e.getKey()).values();
            total += stored.size();
            if (!stored.containsAll(e.getValue()) || stored.size() != e.getValue().size()) lost++;
            for (int i = 0; i < stored.size(); i++) if (stored.get(i) != i + 1) { doubled++; break; }
        }
        System.out.println("PROBE bodies=" + bodies + " committed=" + committed + " rejected=" + rejected + " stored=" + total
                + " accountsLosingEvents=" + lost + " accountsWithTwoWinners=" + doubled + " failures=" + failures);
        assertEquals(0, lost, "a committed event is missing");
        assertEquals(0, doubled, "two appends conditioned on the same state both committed");
        assertEquals(committed.get(), total);
        assertEquals(Map.of().toString(), failures.toString(), "an unexpected failure");
    }

    @AsyncTest(threads = THREADS, invocations = 100, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        String account = "acct-" + (n / (THREADS * 4));
        try {
            State state = read(account);
            int value = state.values().size() + 1;
            TaggedEventMessage<?> event = new GenericTaggedEventMessage<EventMessage>(
                    new GenericEventMessage(new MessageType("deposit"), value), java.util.Set.of(Tag.of("account", account)));
            var condition = AppendCondition.withCriteria(EventCriteria.havingTags(Tag.of("account", account))).withMarker(state.marker());
            try {
                var tx = engine.appendEvents(condition, null, List.of(event)).join();
                tx.commit().join();
                committed.incrementAndGet();
                written.computeIfAbsent(account, k -> new CopyOnWriteArrayList<>()).add(value);
            } catch (java.util.concurrent.CompletionException e) {
                if (e.getCause().getClass().getSimpleName().contains("Rejected") || e.getCause().getClass().getSimpleName().contains("Conflict")) rejected.incrementAndGet();
                else throw e;
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            if (failures.computeIfAbsent(c.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet() < 3) t.printStackTrace(System.out);
        }
    }
}
