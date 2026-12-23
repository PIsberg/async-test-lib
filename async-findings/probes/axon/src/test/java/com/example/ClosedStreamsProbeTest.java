package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.axonframework.eventsourcing.eventstore.AppendCondition;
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
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/**
 * One shared in-memory engine. Each of 8 threads per round appends an event for its own account, sources that
 * account's events to the end and closes the stream. A closed stream must not stay reachable from the engine:
 * the test keeps only weak references to the streams and counts how many survive garbage collection.
 */
class ClosedStreamsProbeTest {
    static final InMemoryEventStorageEngine ENGINE = new InMemoryEventStorageEngine();
    static final Queue<WeakReference<MessageStream<EventMessage>>> closed = new ConcurrentLinkedQueue<>();
    static final AtomicInteger bodies = new AtomicInteger(), eventsRead = new AtomicInteger();

    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 120_000, useVirtualThreads = false)
    void appendSourceAndClose() throws Exception {
        String account = "account-" + bodies.getAndIncrement();
        TaggedEventMessage<?> event = new GenericTaggedEventMessage<EventMessage>(
                new GenericEventMessage(new MessageType("deposit"), 1), Set.of(Tag.of("account", account)));
        ENGINE.appendEvents(AppendCondition.none(), null, List.of(event)).join().commit().join();
        MessageStream<EventMessage> stream = ENGINE.source(
                SourcingCondition.conditionFor(EventCriteria.havingTags(Tag.of("account", account))), null);
        while (stream.next().isPresent()) {
            eventsRead.incrementAndGet();
        }
        stream.close();
        closed.add(new WeakReference<>(stream));
    }

    @AfterAll
    static void closedStreamsCanBeCollected() throws Exception {
        long alive = 0;
        for (int i = 0; i < 20; i++) {
            System.gc();
            Thread.sleep(50);
            alive = closed.stream().filter(r -> r.get() != null).count();
            if (alive == 0) break;
        }
        System.out.println("RESULT bodies=" + bodies + " eventsRead=" + eventsRead + " closedStreamsStillReachable=" + alive + " of " + closed.size());
        assertEquals(0, alive, "closed streams the engine still holds");
    }
}
