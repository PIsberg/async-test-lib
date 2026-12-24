package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentConcurrencyUtilHooks.ParallelForEach;
import se.deversity.asynctest.AgentConcurrencyUtilHooks.StageSlot;

import java.util.Comparator;
import java.util.List;
import java.util.Spliterator;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.stream.BaseStream;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * The woven stages of a pipeline ended by {@code iterator()} (#1172). The pipeline runs a little
 * at a time, inside the caller's {@code hasNext} and {@code next}, and each of those returns
 * only once the work it started is done: a stateful stage such as {@code sorted} evaluates
 * everything upstream, in parallel, inside the first one. So each call lends the stages a fresh
 * {@link ParallelForEach}, which orders the elements after the caller's writes so far, and
 * joins it when the call returns, which orders the caller after them.
 */
final class LentPipeline {
    private final List<StageSlot> stages;

    /** The calls in progress; more than one only for a spliterator's splits on several threads. */
    private int active;

    LentPipeline(List<StageSlot> stages) {
        this.stages = stages;
    }

    /**
     * Runs {@code step} with the stages lent a fresh operation, when no other call on this
     * pipeline is in progress. A spliterator's splits may be traversed on several threads at
     * once (#1240), and one operation lent to two callers would order the helpers after only the
     * first caller's writes: a read of the second caller's write on a helper would be reported
     * as a race. So while calls overlap the stages are lent to nobody, and their helpers' work is
     * dropped as before, a miss rather than a false finding; the next call alone lends again.
     */
    <T> T call(Supplier<T> step) {
        return call(operation -> step.get());
    }

    /**
     * {@link #call(Supplier)}, handing {@code step} the operation it lent, or {@code null} when it
     * lent none, so a spliterator can order its action after the helpers before running it: the
     * action runs inside the call, where an iterator's {@code next} returns only after it (#1240).
     */
    <T> T call(Function<@Nullable ParallelForEach, T> step) {
        if (AsyncTestContext.agentContext() == null) {
            return step.apply(null);
        }
        ParallelForEach parallel = null;
        synchronized (this) {
            active++;
            if (active == 1) {
                parallel = new ParallelForEach(stages);
                ParallelForEach lent = parallel;
                stages.forEach(slot -> slot.operation = lent);
            } else {
                stages.forEach(slot -> slot.operation = null);
            }
        }
        try {
            return step.apply(parallel);
        } finally {
            synchronized (this) {
                active--;
                if (active == 0) {
                    stages.forEach(slot -> slot.operation = null);
                }
            }
            if (parallel != null) {
                parallel.joined();
            }
        }
    }

    /** {@return the woven stages behind {@code receiver} to lend, or {@code null} to iterate it as it was} */
    static @Nullable LentPipeline of(BaseStream<?, ?> receiver) {
        List<StageSlot> stages = AgentConcurrencyUtilHooks.PIPELINES.remove(receiver);
        return stages == null || !receiver.isParallel() || AsyncTestContext.agentContext() == null
                ? null : new LentPipeline(stages);
    }

    /**
     * A spliterator whose traversals lend a pipeline's stages the run (#1240): what it reports
     * about itself is its delegate's, and each split it returns is lent the same way.
     */
    static class LentSpliterator<T> implements Spliterator<T> {
        final LentPipeline lent;
        private final Spliterator<T> inner;

        LentSpliterator(LentPipeline lent, Spliterator<T> inner) {
            this.lent = lent;
            this.inner = inner;
        }

        /** {@return {@code action}, ordered after the helpers of {@code operation} each time it runs} */
        static <A> Consumer<A> joining(@Nullable ParallelForEach operation, Consumer<A> action) {
            return operation == null ? action : value -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(Consumer<? super T> action) {
            return lent.call(operation -> inner.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(Consumer<? super T> action) {
            lent.call(operation -> {
                inner.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        /** A split of a pipeline with a stateful stage may evaluate everything upstream, so it is lent too. */
        @Override
        public @Nullable Spliterator<T> trySplit() {
            Spliterator<T> split = lent.call(inner::trySplit);
            return split == null ? null : new LentSpliterator<>(lent, split);
        }

        @Override
        public long estimateSize() {
            return inner.estimateSize();
        }

        @Override
        public long getExactSizeIfKnown() {
            return inner.getExactSizeIfKnown();
        }

        @Override
        public int characteristics() {
            return inner.characteristics();
        }

        @Override
        public @Nullable Comparator<? super T> getComparator() {
            return inner.getComparator();
        }
    }

    /** {@link LentSpliterator} for an {@code IntStream}. */
    static final class LentIntSpliterator extends LentSpliterator<Integer> implements Spliterator.OfInt {
        private final Spliterator.OfInt ints;

        LentIntSpliterator(LentPipeline lent, Spliterator.OfInt ints) {
            super(lent, ints);
            this.ints = ints;
        }

        private static IntConsumer joining(@Nullable ParallelForEach operation, IntConsumer action) {
            return operation == null ? action : (int value) -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(IntConsumer action) {
            return lent.call(operation -> ints.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(IntConsumer action) {
            lent.call(operation -> {
                ints.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        @Override
        public boolean tryAdvance(Consumer<? super Integer> action) {
            return Spliterator.OfInt.super.tryAdvance(action);
        }

        @Override
        public void forEachRemaining(Consumer<? super Integer> action) {
            Spliterator.OfInt.super.forEachRemaining(action);
        }

        @Override
        public Spliterator.@Nullable OfInt trySplit() {
            Spliterator.OfInt split = lent.call(ints::trySplit);
            return split == null ? null : new LentIntSpliterator(lent, split);
        }
    }

    /** {@link LentSpliterator} for a {@code LongStream}. */
    static final class LentLongSpliterator extends LentSpliterator<Long> implements Spliterator.OfLong {
        private final Spliterator.OfLong longs;

        LentLongSpliterator(LentPipeline lent, Spliterator.OfLong longs) {
            super(lent, longs);
            this.longs = longs;
        }

        private static LongConsumer joining(@Nullable ParallelForEach operation, LongConsumer action) {
            return operation == null ? action : (long value) -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(LongConsumer action) {
            return lent.call(operation -> longs.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(LongConsumer action) {
            lent.call(operation -> {
                longs.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        @Override
        public boolean tryAdvance(Consumer<? super Long> action) {
            return Spliterator.OfLong.super.tryAdvance(action);
        }

        @Override
        public void forEachRemaining(Consumer<? super Long> action) {
            Spliterator.OfLong.super.forEachRemaining(action);
        }

        @Override
        public Spliterator.@Nullable OfLong trySplit() {
            Spliterator.OfLong split = lent.call(longs::trySplit);
            return split == null ? null : new LentLongSpliterator(lent, split);
        }
    }

    /** {@link LentSpliterator} for a {@code DoubleStream}. */
    static final class LentDoubleSpliterator extends LentSpliterator<Double> implements Spliterator.OfDouble {
        private final Spliterator.OfDouble doubles;

        LentDoubleSpliterator(LentPipeline lent, Spliterator.OfDouble doubles) {
            super(lent, doubles);
            this.doubles = doubles;
        }

        private static DoubleConsumer joining(@Nullable ParallelForEach operation, DoubleConsumer action) {
            return operation == null ? action : (double value) -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(DoubleConsumer action) {
            return lent.call(operation -> doubles.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(DoubleConsumer action) {
            lent.call(operation -> {
                doubles.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        @Override
        public boolean tryAdvance(Consumer<? super Double> action) {
            return Spliterator.OfDouble.super.tryAdvance(action);
        }

        @Override
        public void forEachRemaining(Consumer<? super Double> action) {
            Spliterator.OfDouble.super.forEachRemaining(action);
        }

        @Override
        public Spliterator.@Nullable OfDouble trySplit() {
            Spliterator.OfDouble split = lent.call(doubles::trySplit);
            return split == null ? null : new LentDoubleSpliterator(lent, split);
        }
    }
}
