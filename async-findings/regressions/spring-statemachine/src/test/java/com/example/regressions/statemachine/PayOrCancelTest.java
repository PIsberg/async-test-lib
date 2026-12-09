package com.example.regressions.statemachine;

// caught-by #1907: SPEC RunOutcomes.assertRunAtMostOnce

import org.junit.jupiter.api.Test;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.statemachine.StateMachine;
import org.springframework.statemachine.StateMachineEventResult;
import org.springframework.statemachine.config.StateMachineBuilder;
import reactor.core.publisher.Mono;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.RunOutcomes;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.statemachine.Runs.causeChain;
import static com.example.regressions.statemachine.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Statemachine 4.0.2: of two events sent at once to one machine, where only one can apply,
 * both callers are told {@code ACCEPTED}, both {@code complete()} calls finish without error, and
 * one event is silently dropped (async-findings report 68, #1907; upstream
 * spring-statemachine #802, project archived and unmaintained). {@code AbstractStateMachine.acceptEvent}
 * finds a transition from the current state, queues the event and returns {@code ACCEPTED};
 * {@code ReactiveStateMachineExecutor.handleTriggerTrans} later drops a transition whose source is
 * no longer the current state and completes the caller's result as if it had run.
 *
 * <p>An order machine goes from {@code NEW} to {@code PAID} on {@code PAY} or to {@code CANCELLED}
 * on {@code CANCEL}. Two workers per round share a new machine of their own, line up on a
 * rendezvous, and one sends {@code PAY} while the other sends {@code CANCEL}, each waiting for its
 * results' {@code complete()}. The invariant, checked by {@link RunOutcomes#assertRunAtMostOnce()}
 * with each event as one submission and its transition's action as its run (#1939): exactly one
 * transition runs, and a caller told {@code ACCEPTED} had its own transition run. The report saw both told {@code ACCEPTED} in 984 to 996 of 1000
 * rounds; this allows 50, and the runner stops at the first failing round. The twin sends the same
 * two events with each send and its wait for {@code complete()} under a per-machine lock, the
 * serialization the report recommends, so the second caller is told {@code DENIED}.
 */
class PayOrCancelTest {

    private static final int ROUNDS = 50;

    enum S { NEW, PAID, CANCELLED }

    enum E { PAY, CANCEL }

    /** One machine per round; each transition records its event's run. */
    private static final class Order {
        final StateMachine<S, E> machine;
        final AtomicInteger actions = new AtomicInteger();

        Order(int round, RunOutcomes outcomes) {
            try {
                var b = StateMachineBuilder.<S, E>builder();
                b.configureConfiguration().withConfiguration().autoStartup(false);
                b.configureStates().withStates().initial(S.NEW).states(EnumSet.allOf(S.class));
                b.configureTransitions()
                        .withExternal().source(S.NEW).target(S.PAID).event(E.PAY).action(c -> ran(outcomes, round, E.PAY))
                        .and().withExternal().source(S.NEW).target(S.CANCELLED).event(E.CANCEL).action(c -> ran(outcomes, round, E.CANCEL));
                machine = b.build();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            machine.startReactively().block();
        }

        private void ran(RunOutcomes outcomes, int round, E event) {
            actions.incrementAndGet();
            outcomes.recordRun(id(round, event));
        }

        /** Sends the event, waits for every result to complete, and says whether the caller was told ACCEPTED. */
        boolean send(E event) {
            List<StateMachineEventResult<S, E>> results = machine
                    .sendEvent(Mono.just(MessageBuilder.withPayload(event).build())).collectList().block();
            results.forEach(r -> r.complete().block());
            return results.stream().anyMatch(r -> r.getResultType() == StateMachineEventResult.ResultType.ACCEPTED);
        }
    }

    /** One event sent in one round: what must run at most once. */
    private static String id(int round, E event) {
        return "round " + round + " " + event;
    }

    private static void run(boolean serialized) throws Throwable {
        RunOutcomes outcomes = new RunOutcomes();
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Order> orders = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / 2;
            E event = body % 2 == 0 ? E.PAY : E.CANCEL;
            Order order = orders.computeIfAbsent(round, r -> new Order(r, outcomes));
            AsyncTestContext.rendezvous(); // both callers hold the same NEW machine
            boolean accepted;
            if (serialized) {
                synchronized (order) {
                    accepted = order.send(event);
                }
            } else {
                accepted = order.send(event);
            }
            outcomes.recordSubmission(id(round, event), accepted);
            AsyncTestContext.rendezvous(); // both sends have completed
            if (event == E.PAY) {
                try {
                    if (order.actions.get() != 1) {
                        throw new AssertionError(order.actions.get() + " transition actions ran in round " + round
                                + ", expected exactly 1");
                    }
                    outcomes.assertRunAtMostOnce();
                } finally {
                    order.machine.stopReactively().block();
                    orders.remove(round);
                }
            }
        });
    }

    @Test
    void bothCallersAreToldAcceptedWhileOneEventIsDropped() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("were accepted and never ran: round "), causeChain(thrown));
    }

    @Test
    void sendsSerializedPerMachineTellTheSecondCallerItWasDenied() throws Throwable {
        run(true);
    }
}
