package se.deversity.asynctest.agent;

import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import org.jspecify.annotations.Nullable;

import java.lang.instrument.IllegalClassFormatException;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * Takes the agent's code out of the loaded classes and puts it back (#2334).
 *
 * <p>Woven code is slower, which can hide a race that a test's own checks catch without the agent. A flag that made the
 * hooks return at once would not help: with such a field hook the race measured on Eclipse RDF4J stayed 19 times rarer
 * than without the agent. So the classes get their own bytes again, by a retransformation in which this transformer
 * hands back nothing. In a JVM that did so 48 to 64 of 100 rounds caught that race, against 57 with no agent and 1 with
 * the code in.
 *
 * <p>The woven bytes are kept the first time they are put back. Weaving takes about 4 ms a class, and a suite may switch
 * for every test.
 */
final class WovenCodeSwitch extends ResettableClassFileTransformer.WithDelegation implements ToIntFunction<Boolean> {

    /** What a class was woven to, and from what: an agent that loaded earlier may hand on something else next time. */
    private static final class Woven {

        private final int from;
        private final byte[] bytes;

        Woven(byte[] original, byte[] bytes) {
            this.from = Arrays.hashCode(original);
            this.bytes = bytes;
        }

        boolean isFrom(byte[] original) {
            return from == Arrays.hashCode(original);
        }
    }

    private final Instrumentation inst;

    /** The classes this agent changed, by name. */
    private final Set<String> woven = ConcurrentHashMap.newKeySet();

    /** The classes that loaded while the code was out, by name. */
    private final Set<String> missed = ConcurrentHashMap.newKeySet();

    private final Map<Class<?>, Woven> kept = Collections.synchronizedMap(new WeakHashMap<>());

    private volatile boolean out;

    /** The thread in {@link #applyAsInt}; a retransformation on any other is somebody else's. */
    private volatile @Nullable Thread switching;

    WovenCodeSwitch(ResettableClassFileTransformer weaving, Instrumentation inst) {
        super(weaving);
        this.inst = inst;
    }

    @Override
    public byte @Nullable [] transform(@Nullable Module module, @Nullable ClassLoader loader, @Nullable String name,
                                       @Nullable Class<?> loaded, @Nullable ProtectionDomain domain, byte[] original)
            throws IllegalClassFormatException {
        boolean switched = loaded != null && Thread.currentThread() == switching; // NOPMD CompareObjectsWithEquals - identity
        if (loaded != null && !switched) {
            kept.remove(loaded); // woven again for a reason the kept bytes know nothing of (#715)
        }
        String dotted = name == null ? "" : name.replace('/', '.');
        byte @Nullable [] result = null; // which tells the JVM to leave the class as it is
        if (!out) {
            Woven before = switched ? kept.get(loaded) : null;
            if (before != null && before.isFrom(original)) {
                return before.bytes;
            }
            result = classFileTransformer.transform(module, loader, name, loaded, domain, original);
            if (result != null) {
                woven.add(dotted);
                if (switched) {
                    kept.put(loaded, new Woven(original, result));
                }
            }
        } else if (loaded == null && loader != null
                && AsyncTestAgent.IGNORED_PREFIXES.stream().noneMatch(dotted::startsWith)) {
            missed.add(dotted);
        }
        return result; // NOPMD ReturnEmptyCollectionRatherThanNull - an empty array would be a broken class to the JVM
    }

    /**
     * Takes the code out, or puts it back.
     *
     * @param takeOut {@code true} to take it out
     * @return how many classes changed; 0 when it was that way already
     */
    @Override
    public synchronized int applyAsInt(Boolean takeOut) {
        if (out == takeOut) {
            return 0;
        }
        out = takeOut; // first, so a class that loads from here on is on the right side
        List<Class<?>> classes = new ArrayList<>();
        Set<String> found = new HashSet<>();
        for (Class<?> type : inst.getAllLoadedClasses()) {
            boolean late = !takeOut && missed.contains(type.getName());
            if ((late || woven.contains(type.getName())) && inst.isModifiableClass(type)) {
                classes.add(type);
                found.add(type.getName());
            }
        }
        if (!takeOut) {
            missed.removeAll(found); // one that is still being defined is not in the list yet: the next time
        }
        switching = Thread.currentThread();
        try {
            int changed = 0;
            for (int from = 0; from < classes.size(); from += AsyncTestAgent.RETRANSFORM_BATCH_SIZE) {
                changed += retransform(classes.subList(from,
                        Math.min(from + AsyncTestAgent.RETRANSFORM_BATCH_SIZE, classes.size())));
            }
            return changed;
        } finally {
            switching = null;
        }
    }

    /** {@return how many of {@code batch} the JVM took} One it refuses costs only itself. */
    private int retransform(List<Class<?>> batch) {
        try {
            inst.retransformClasses(batch.toArray(new Class<?>[0]));
            return batch.size();
        } catch (Throwable refused) { // NOPMD - broad by design: InternalError and VerifyError among them
            if (batch.size() > 1) {
                return batch.stream().mapToInt(type -> retransform(List.of(type))).sum();
            }
            if (!out) { // one the code cannot be taken out of only stays slow
                System.err.println("[ASYNC-TEST-AGENT] Could not re-weave already-loaded class " + batch.get(0).getName()
                        + " after rounds without the agent's code: " + refused);
            }
            return 0;
        }
    }
}
