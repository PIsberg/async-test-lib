package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The sequential behaviour a concurrent object must be explainable by: what one operation does to
 * the object's state, and what it returns, when nothing else runs at the same time.
 *
 * <p>{@link OperationHistory#assertLinearizable(SequentialSpec)} searches for an order of a round's
 * operations, consistent with real time, in which applying them one at a time to this model gives
 * what the workers saw. The search backtracks, so it works on copies: {@link #copy} must
 * return a state that later {@link #apply} calls cannot change through the original. A state should
 * also implement {@code equals} and {@code hashCode} by value, which lets the search skip a
 * (placed operations, state) pair it already ruled out; arrays are compared by content.
 *
 * @param <M> the model's state
 * @since 1.13.0
 */
@API(status = Status.EXPERIMENTAL, since = "1.13.0")
public interface SequentialSpec<M> {

    /** {@return a fresh model in the state the object under test starts in} */
    M initial();

    /**
     * {@return a copy of {@code state} that {@link #apply} on either cannot change in the other}
     *
     * @param state the state to copy
     */
    M copy(M state);

    /**
     * Applies one operation to {@code state}, as the object would if it ran alone, and returns the
     * result it would give. May mutate {@code state}; the search hands it a copy.
     *
     * @param state     the model's state, to update
     * @param operation the operation's name, as recorded
     * @param argument  the operation's argument, as recorded
     * @return the result the operation returns, compared with the recorded one by
     *         {@link Objects#equals}
     */
    @Nullable Object apply(M state, String operation, @Nullable Object argument);

    /**
     * Applies one operation to {@code state}, as {@link #apply} does, and says whether
     * {@code result} is an answer the object may give. By default only the one {@link #apply} returns
     * is. Override it when several answers are right, such as for a cache that may return an old
     * value for a while (#1737). {@link #apply} still handles a call that threw, which has no result.
     *
     * @param state     the model's state, to update
     * @param operation the operation's name, as recorded
     * @param argument  the operation's argument, as recorded
     * @param result    the result the worker saw
     * @return whether the object may return {@code result} here
     * @since 1.15.1
     */
    default boolean accepts(M state, String operation, @Nullable Object argument, @Nullable Object result) {
        return Objects.equals(apply(state, operation, argument), result);
    }

    /**
     * {@return a ready-made spec for a cache or a loader: a read that starts after a write has
     * finished must see that write, or a newer one} A read that overlaps a write may see either value.
     *
     * <p>Record {@code write} with {@code Map.entry(key, value)} as its argument, around the change
     * of the source the cache reads from, and {@code read} with the key as its argument. What a
     * {@code write} returns is not checked. A waiter that joins another caller's fetch breaks the
     * rule when that fetch began before a write the waiter should see. Use
     * {@link OperationHistory.Partition#byKey()} to check each key on its own.
     *
     * <p>A cache that returns old values on purpose, such as one with a time to live, breaks this rule
     * and is reported. Write a spec with its own {@link #accepts} for it.
     *
     * @param initial the value of a key before its first write
     * @since 1.15.1
     */
    static SequentialSpec<Map<Object, Object>> latestWrite(Function<Object, ?> initial) {
        Objects.requireNonNull(initial, "initial");
        return new SequentialSpec<>() {
            @Override
            public Map<Object, Object> initial() {
                return new HashMap<>();
            }

            @Override
            public Map<Object, Object> copy(Map<Object, Object> state) {
                return new HashMap<>(state);
            }

            @Override
            public @Nullable Object apply(Map<Object, Object> state, String operation, @Nullable Object argument) {
                if ("read".equals(operation)) {
                    return state.containsKey(argument) ? state.get(argument) : initial.apply(argument);
                }
                if ("write".equals(operation) && argument instanceof Map.Entry<?, ?> entry) {
                    state.put(entry.getKey(), entry.getValue());
                    return null;
                }
                throw new IllegalArgumentException("latestWrite knows read(key) and write(Map.entry(key, value)), not "
                        + operation + "(" + argument + ")");
            }

            @Override
            public boolean accepts(Map<Object, Object> state, String operation, @Nullable Object argument,
                                   @Nullable Object result) {
                Object expected = apply(state, operation, argument);
                return "write".equals(operation) || Objects.equals(expected, result);
            }
        };
    }

    /**
     * {@return a ready-made spec for a pool: no item is lent to two callers at once, and at most
     * {@code limit} items are out} Items are told apart by identity, not by {@code equals}.
     *
     * <p>Record {@code borrow} around the call that takes an item, returning that item, or
     * {@code null} when the pool had none, and {@code giveBack} with the item as its argument around
     * the call that returns it. Giving back an item that is not out is reported. What
     * {@code giveBack} returns is not checked. A pool that takes items back by itself, such as after
     * a timeout, does not fit this rule.
     *
     * @param limit the most items that may be out at once, at least 1
     * @since 1.15.1
     */
    static SequentialSpec<Set<Object>> loans(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        return new SequentialSpec<>() {
            @Override
            public Set<Object> initial() {
                return Collections.newSetFromMap(new IdentityHashMap<>());
            }

            @Override
            public Set<Object> copy(Set<Object> state) {
                Set<Object> copy = initial();
                copy.addAll(state);
                return copy;
            }

            @Override
            public @Nullable Object apply(Set<Object> state, String operation, @Nullable Object argument) {
                accepts(state, operation, argument, null); // a borrow that threw lent nothing
                return null;
            }

            @Override
            public boolean accepts(Set<Object> state, String operation, @Nullable Object argument,
                                   @Nullable Object result) {
                return switch (operation) {
                    case "borrow" -> result == null || (state.size() < limit && state.add(result));
                    case "giveBack" -> state.remove(argument);
                    default -> throw new IllegalArgumentException(
                            "loans knows borrow() and giveBack(item), not " + operation);
                };
            }
        };
    }

    /**
     * {@return a ready-made spec for a pool that must lend clean items: the {@link #loans} rules,
     * and every item lent is clean} No open transaction, no lock left held, no half-written buffer
     * (#1941).
     *
     * <p>Whether an item is clean is decided by the test, when it is lent: record {@code borrow}
     * returning a {@link Lent} with the item and what the test's own probe said about it, such as
     * {@code new Lent(connection, connection.getAutoCommit())}, or {@code null} when the pool had
     * none. The probe runs inside the recorded call, so it sees the item as the borrower got it. A
     * borrow that returns anything else is refused with {@link IllegalArgumentException}. Record
     * {@code giveBack} with the item, as for {@link #loans}. A dirty item given back is fine: the
     * pool is expected to clean it before it lends it again.
     *
     * @param limit the most items that may be out at once, at least 1
     * @since 1.15.2
     */
    static SequentialSpec<Set<Object>> cleanLoans(int limit) {
        SequentialSpec<Set<Object>> loans = loans(limit);
        return new SequentialSpec<>() {
            @Override
            public Set<Object> initial() {
                return loans.initial();
            }

            @Override
            public Set<Object> copy(Set<Object> state) {
                return loans.copy(state);
            }

            @Override
            public @Nullable Object apply(Set<Object> state, String operation, @Nullable Object argument) {
                return loans.apply(state, operation, argument); // a borrow that threw lent nothing
            }

            @Override
            public boolean accepts(Set<Object> state, String operation, @Nullable Object argument,
                                   @Nullable Object result) {
                if (!"borrow".equals(operation) || result == null) {
                    return loans.accepts(state, operation, argument, result);
                }
                if (!(result instanceof Lent lent)) {
                    throw new IllegalArgumentException("cleanLoans needs borrow to return a SequentialSpec.Lent "
                            + "(the item and whether it was clean when lent), not " + result);
                }
                return lent.item() == null || (lent.clean() && loans.accepts(state, operation, argument, lent.item()));
            }
        };
    }

    /**
     * One lend, as {@link #cleanLoans} reads a {@code borrow}: the item, and whether the test's probe
     * found it clean when it was lent.
     *
     * @param item  the item lent, or {@code null} when the pool had none
     * @param clean whether the item was clean when the borrower got it
     * @since 1.15.2
     */
    record Lent(@Nullable Object item, boolean clean) {
    }

    /**
     * {@return a ready-made spec for a claim: at most {@code limit} callers hold a key at once}
     * Insert-if-absent, a compare-and-swap expecting one value, a deduplication id and a per-user
     * limit all have this shape (#1940).
     *
     * <p>Record {@code claim} with the key as its argument around the call that tries to win it,
     * returning what tells a win from a loss: {@code true} or any value but {@code false} and
     * {@code null}, such as a new id, is a win; {@code false} or {@code null} is a loss. Wrap a call
     * that refuses by throwing so that it returns {@code false} then, since a claim that threw
     * won nothing. Record {@code release} with the key around the call that gives a win back, if
     * the object has one. Releasing a key nobody holds is reported. What {@code release} returns is
     * not checked. Use {@link OperationHistory.Partition#byKey()} to check each key on its own.
     *
     * <p>A loss is always accepted, so this checks only that no key has more than {@code limit}
     * winners at once, not that a caller lost only when the key was taken: a {@code tryLock} that
     * fails spuriously fits the rule, and so does a {@code putIfAbsent} that wrongly refuses.
     *
     * @param limit the most callers that may hold one key at once, at least 1
     * @since 1.15.2
     */
    static SequentialSpec<Map<Object, Integer>> winners(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        return new SequentialSpec<>() {
            @Override
            public Map<Object, Integer> initial() {
                return new HashMap<>();
            }

            @Override
            public Map<Object, Integer> copy(Map<Object, Integer> state) {
                return new HashMap<>(state);
            }

            @Override
            public @Nullable Object apply(Map<Object, Integer> state, String operation, @Nullable Object argument) {
                accepts(state, operation, argument, null); // a claim that threw won nothing
                return null;
            }

            @Override
            public boolean accepts(Map<Object, Integer> state, String operation, @Nullable Object argument,
                                   @Nullable Object result) {
                int held = state.getOrDefault(argument, 0);
                return switch (operation) {
                    case "claim" -> {
                        if (result == null || Boolean.FALSE.equals(result)) {
                            yield true;
                        }
                        state.put(argument, held + 1);
                        yield held < limit;
                    }
                    case "release" -> {
                        if (held <= 1) {
                            state.remove(argument);
                        } else {
                            state.put(argument, held - 1);
                        }
                        yield held > 0;
                    }
                    default -> throw new IllegalArgumentException(
                            "winners knows claim(key) and release(key), not " + operation);
                };
            }
        };
    }

    /**
     * {@return a spec built from three functions}
     *
     * @param <M>     the model's state
     * @param initial a fresh initial state per call
     * @param copy    a copy of a state
     * @param step    one operation applied to a state, returning its result
     */
    static <M> SequentialSpec<M> of(Supplier<M> initial, UnaryOperator<M> copy, Step<M> step) {
        Objects.requireNonNull(initial, "initial");
        Objects.requireNonNull(copy, "copy");
        Objects.requireNonNull(step, "step");
        return new SequentialSpec<>() {
            @Override
            public M initial() {
                return initial.get();
            }

            @Override
            public M copy(M state) {
                return copy.apply(state);
            }

            @Override
            public @Nullable Object apply(M state, String operation, @Nullable Object argument) {
                return step.apply(state, operation, argument);
            }
        };
    }

    /**
     * One operation applied to a model state.
     *
     * @param <M> the model's state
     */
    @FunctionalInterface
    interface Step<M> {
        /**
         * {@return the result of {@code operation} applied to {@code state}}
         *
         * @param state     the state, which the step may mutate
         * @param operation the operation's name
         * @param argument  the operation's argument
         */
        @Nullable Object apply(M state, String operation, @Nullable Object argument);
    }
}
