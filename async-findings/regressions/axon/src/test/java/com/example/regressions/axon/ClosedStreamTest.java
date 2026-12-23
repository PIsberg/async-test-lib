package com.example.regressions.axon;

// caught-by #1893: INVARIANT

import com.example.regressions.usefulness.Usefulness;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.axon.Runs.causeChain;
import static com.example.regressions.axon.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Axon Framework 5.4.2 ({@code axon-eventsourcing}): {@code InMemoryEventStorageEngine.source} and
 * {@code stream} add every stream to {@code openStreams} and nothing removes it, since {@code close()}
 * only moves the stream's position (async-findings report 52, #1893). So the engine holds every
 * stream ever opened, and every commit calls back each of them: the report measured 80,000 streams
 * held after 80,000 closed reads, and a read slowing from 15 to 68 microseconds.
 *
 * <p>An application sees it through the stream's own API: a callback registered with {@code
 * setCallback} keeps being called after {@code close()}, which {@code MessageStream} documents as
 * the consumer's cancellation that lets the implementation release all resources. Four workers per
 * round source one account's events, register a counting callback and read to the end; then each
 * closes its stream, one worker appends and commits an event, and every worker checks its callback.
 * The invariant: a commit calls back the streams still open, and none that were closed. The test
 * closes before the commit and asserts no later call. The twin closes after the commit and asserts
 * the commit did call back every open stream, which shows the callbacks are counted and reached.
 */
class ClosedStreamTest {

    private static final int THREADS = 4;
    private static final int ROUNDS = 10;
    private static final org.axonframework.messaging.eventstreaming.Tag ACCOUNT =
            org.axonframework.messaging.eventstreaming.Tag.of("account", "a");

    private static void run(boolean closeBeforeCommit) throws Throwable {
        InMemoryEventStorageEngine engine = new InMemoryEventStorageEngine();
        append(engine, 0);
        AtomicInteger bodies = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / THREADS;
            boolean committer = body % THREADS == 0;
            AtomicInteger calls = new AtomicInteger();
            MessageStream<EventMessage> stream = engine.source(
                    SourcingCondition.conditionFor(EventCriteria.havingTags(ACCOUNT)), null);
            stream.setCallback(calls::incrementAndGet);
            while (stream.next().isPresent()) {
                // read to the end, as an event-sourced load does
            }
            if (closeBeforeCommit) {
                stream.close();
            }
            int before = calls.get();
            Usefulness.meet(); // every worker has read its stream
            if (committer) {
                append(engine, round + 1);
            }
            Usefulness.meet(); // the commit has returned
            int after = calls.get();
            if (closeBeforeCommit && after != before) {
                throw new AssertionError("a closed stream was called back " + (after - before)
                        + " times by a later commit in round " + round);
            }
            if (!closeBeforeCommit) {
                stream.close();
                if (after == before) {
                    throw new AssertionError("the twin's open stream was not called back by the commit in round " + round);
                }
            }
        });
    }

    private static void append(InMemoryEventStorageEngine engine, int value) {
        TaggedEventMessage<?> event = new GenericTaggedEventMessage<EventMessage>(
                new GenericEventMessage(new MessageType("deposit"), value), Set.of(ACCOUNT));
        engine.appendEvents(AppendCondition.none(), null, List.of(event)).join().commit().join();
    }

    @Test
    @Tag("async-finding-1893")
    void aClosedStreamIsStillCalledBackByEveryLaterCommit() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true));
        assertTrue(causeChain(thrown).contains("a closed stream was called back"), causeChain(thrown));
    }

    @Test
    void anOpenStreamIsCalledBackByTheCommit() throws Throwable {
        run(false);
    }
}
