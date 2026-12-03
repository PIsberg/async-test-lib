package com.example;

import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.statemachine.listener.StateMachineListenerAdapter;
import org.springframework.statemachine.StateMachine;
import org.springframework.statemachine.StateMachineEventResult;
import org.springframework.statemachine.config.StateMachineBuilder;
import reactor.core.publisher.Mono;

/** An order machine: PAY once (NEW to PAID), NOTE any number of times (internal, while PAID), SHIP once. */
public final class Orders {
    public enum S { NEW, PAID, SHIPPED, CANCELLED }
    public enum E { PAY, NOTE, SHIP, CANCEL }

    public static final class Order {
        public final AtomicInteger charged = new AtomicInteger();
        public final AtomicInteger noted = new AtomicInteger();
        public final AtomicInteger shipped = new AtomicInteger();
        public final AtomicInteger inAction = new AtomicInteger();
        public final AtomicInteger overlaps = new AtomicInteger();
        public final AtomicInteger cancelled = new AtomicInteger();
        public final AtomicInteger notAccepted = new AtomicInteger();
        public final AtomicInteger errors = new AtomicInteger();
        public StateMachine<S, E> machine;

        private void action(AtomicInteger counter) {
            if (inAction.incrementAndGet() > 1) {
                overlaps.incrementAndGet();
            }
            Thread.yield();
            counter.incrementAndGet();
            inAction.decrementAndGet();
        }

        /** True when the machine accepted the event; sends it and waits until the call completes. */
        public boolean send(E event) {
            var results = machine.sendEvent(Mono.just(MessageBuilder.withPayload(event).build()))
                    .collectList().block();
            results.forEach(r -> r.complete().block());
            return results.stream().anyMatch(r -> r.getResultType() == StateMachineEventResult.ResultType.ACCEPTED);
        }
    }

    public static Order create() {
        Order order = new Order();
        try {
            var b = StateMachineBuilder.<S, E>builder();
            b.configureConfiguration().withConfiguration().autoStartup(false);
            b.configureStates().withStates().initial(S.NEW).states(EnumSet.allOf(S.class));
            b.configureTransitions()
                    .withExternal().source(S.NEW).target(S.PAID).event(E.PAY).action(c -> order.action(order.charged))
                    .and().withExternal().source(S.NEW).target(S.CANCELLED).event(E.CANCEL).action(c -> order.action(order.cancelled))
                    .and().withInternal().source(S.PAID).event(E.NOTE).action(c -> order.action(order.noted))
                    .and().withExternal().source(S.PAID).target(S.SHIPPED).event(E.SHIP).action(c -> order.action(order.shipped));
            order.machine = b.build();
            order.machine.addStateListener(new StateMachineListenerAdapter<>() {
                @Override
                public void eventNotAccepted(Message<E> event) {
                    order.notAccepted.incrementAndGet();
                }

                @Override
                public void stateMachineError(StateMachine<S, E> machine, Exception exception) {
                    order.errors.incrementAndGet();
                }
            });
            order.machine.startReactively().block();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return order;
    }
}
