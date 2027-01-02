package se.deversity.asynctest.agent;

import net.bytebuddy.agent.builder.AgentBuilder;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps a thread that is weaving a class from weaving those that it loads for that, as Byte Buddy's own lock does, but runs no
 * code of the program's (#2382).
 *
 * <p>Byte Buddy's keeps the threads themselves in a map, and so calls {@code hashCode()} on them, in a monitor that others
 * wait for as they load a class. A thread of a class of the program's own may do anything there. One whose {@code hashCode()}
 * was woven needed a class that another thread was initializing, and that one waited for the monitor: neither went on. One
 * that threw left the class that was loading unwoven, and so did one that equals a thread that was weaving.
 *
 * <p>The monitor stays, for what it is there for: that the map itself may load a class of the JDK's.
 */
final class TransformingThreads extends AgentBuilder.CircularityLock.WithInnerClassLoadingLock {

    /** The ids of the threads that are weaving a class: {@link Thread#threadId()} is final, and no id is given twice. */
    private final Set<Long> weaving = ConcurrentHashMap.newKeySet();

    TransformingThreads() {
        super(DEFAULT_SIZE);
    }

    @Override
    protected boolean doAcquire() {
        return weaving.add(Thread.currentThread().threadId());
    }

    @Override
    public void release() {
        weaving.remove(Thread.currentThread().threadId());
    }
}
