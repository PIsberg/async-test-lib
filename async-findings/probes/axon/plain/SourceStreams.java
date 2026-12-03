import java.lang.reflect.Field;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.axonframework.eventsourcing.eventstore.AppendCondition;
import org.axonframework.eventsourcing.eventstore.GenericTaggedEventMessage;
import org.axonframework.eventsourcing.eventstore.SourcingCondition;
import org.axonframework.eventsourcing.eventstore.TaggedEventMessage;
import org.axonframework.eventsourcing.eventstore.inmemory.InMemoryEventStorageEngine;
import org.axonframework.messaging.core.MessageType;
import org.axonframework.messaging.eventhandling.EventMessage;
import org.axonframework.messaging.eventhandling.GenericEventMessage;
import org.axonframework.messaging.eventstreaming.EventCriteria;
import org.axonframework.messaging.eventstreaming.Tag;

/**
 * Axon only, one thread, no agent: reads one event stream to its end and closes it, again and again,
 * and prints how many streams the engine still holds and what a read costs.
 */
public class SourceStreams {
    public static void main(String[] args) throws Exception {
        InMemoryEventStorageEngine engine = new InMemoryEventStorageEngine();
        TaggedEventMessage<?> event = new GenericTaggedEventMessage<EventMessage>(
                new GenericEventMessage(new MessageType("deposit"), 1), Set.of(Tag.of("account", "a")));
        engine.appendEvents(AppendCondition.none(), null, List.of(event)).join().commit().join();
        Field field = InMemoryEventStorageEngine.class.getDeclaredField("openStreams");
        field.setAccessible(true);
        int done = 0;
        for (int target : new int[] {10_000, 20_000, 40_000, 80_000}) {
            long begin = System.nanoTime();
            int batch = target - done;
            for (; done < target; done++) {
                var stream = engine.source(SourcingCondition.conditionFor(EventCriteria.havingTags(Tag.of("account", "a"))), null);
                while (stream.next().isPresent()) {
                }
                stream.close();
            }
            System.out.println("RESULT reads=" + done + " streamsStillHeld=" + ((Collection<?>) field.get(engine)).size()
                    + " microsPerReadInThisBatch=" + (System.nanoTime() - begin) / 1000 / batch);
        }
    }
}
