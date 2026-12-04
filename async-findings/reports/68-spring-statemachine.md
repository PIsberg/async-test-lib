# Spring Statemachine 4.0.2: two callers are both told their event was accepted, and one event is silently dropped [high, known upstream, project unmaintained]

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. spring-statemachine-core 4.0.2 (the newest release in Maven Central metadata, read 2026-12-03) and commons-logging 1.4.0. Probe `spring-statemachine/`, agent `fields=true;collections=true`, `includes=com.example;org.springframework.statemachine`, license mock mode.

Picked for severity: state machines drive order and payment lifecycles, where an event reported as accepted and then ignored is a lost command.

## The defect

One order machine: `NEW` goes to `PAID` on `PAY` or to `CANCELLED` on `CANCEL`. `spring-statemachine/src/main/java/com/example/PayOrCancel.java` (no async-test-lib) sends both, waits for each result's `complete()`, and asks what each caller was told. 1000 fresh machines per run.

| Sends | Runs | Both told `ACCEPTED` | Both actions ran | Listener `eventNotAccepted` or `stateMachineError` in those rounds |
|---|---|---|---|---|
| one after the other (control) | 2 | 0 | 0 | 0 |
| at the same moment | 3 | 984, 996, 991 | 0 | 0 |

In the three concurrent runs the order ended `PAID` 396, 729 and 423 times and `CANCELLED` 588, 267 and 568 times. The other caller got `ACCEPTED`, its `complete()` finished without error, and nothing ran.

`Plain.java` sends the same event from several threads: with 2 and 6 callers, `PAY` was reported accepted more than once in 940 and 872 of 1000 rounds, while the action ran once. No action ran twice, actions did not overlap, and an internal transition ran once per send.

## Cause

Read in the 4.0.2 sources. `AbstractStateMachine.acceptEvent` looks for a transition from the current state, queues the event and returns `ACCEPTED`. `ReactiveStateMachineExecutor.handleTriggerTrans` later drops any transition whose source is no longer the current state, and the queue item's callback is completed as for a handled event. Nothing between the two reports the drop.

## Upstream

[spring-statemachine #802](https://github.com/spring-attic/spring-statemachine/issues/802) (2019) describes this case. It was closed with a note that 3.x's reactive API was needed for it; in 4.0.2 the caller still gets no signal. The repository is archived in `spring-attic` and its README says the project is no longer maintained, so no fix should be expected.

## What to do as a user

Do not read `ACCEPTED` as "this event took effect" when one machine instance can receive events from more than one thread. Serialize `sendEvent` and the wait for `complete()` per instance, or check the resulting state afterwards. The reference documentation pages read here (sending events, configuration, FAQ) were not found to state either. This probe did not run the serialized variant across threads; the control is two sends in sequence.

## async-test-lib

`OrderProbeTest` (6 threads, 100 rounds, three paying and three cancelling each order), 2 runs: the probe's invariant fails with more than one caller told `ACCEPTED` for 97 of 100 orders; every order had exactly one applied event. No VERDICT or FACT report. `AtomicityValidator` (PROMPT) names `AbstractStateMachine.currentState` and `ReactiveStateMachineExecutor.queuedMessage` as read and written across threads; the first is the field the decision above is taken on. This is the check-then-act across a queue that no detector decides. No new async-test-lib defect.

## Not verified

- Releases other than 4.0.2.
- Distributed and persisted machines, deferred events, regions, timers.
- How often callers collide in a real application; the sends here are released together.

## Also in this iteration: a corpus-eval failure in this repository

Corpus Eval (Java 21) failed on the pull request for report 67: rows that spin until a peer publishes had taken every virtual-thread carrier. Fixed in #1787; the library side is [#1786](https://github.com/PIsberg/async-test-lib/issues/1786).
