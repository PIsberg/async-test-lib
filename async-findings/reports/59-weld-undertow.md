# Weld 7.0.0 and Undertow 2.4.4 held under first-use and logout races

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. weld-se-core 7.0.0.Final and undertow-core 2.4.4.Final, read from Maven Central metadata 2026-12-03. Probes `weld/` and `undertow/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a CDI container that builds a singleton twice or shares a request bean, and a web server where a session survives its logout.

## Weld SE: held

`WeldProbeTest`, 8 threads, 25 rounds. Every body boots a fresh container and six threads use it for the first time at once. Same result in 3 of 3 runs, per run:

| Check | Result |
|---|---|
| Containers; application-scoped bean, singleton and produced singleton built | 200; 200, 200, 200 |
| A bean seen before `@PostConstruct` finished; two produced instances in one container | 0; 0 |
| Request beans built, destroyed, shared between threads | 1200, 1200, 0 |
| Asynchronous events fired and observed | 1200, 1200 |

`AtomicityValidator` and `SharedCollectionDetector` reported at PROMPT. `SleepInLockDetector` reported a VERDICT that is accurate: the probe's own `@PostConstruct` sleeps 2 ms while Weld holds its creation lock.

## Undertow: logout against a concurrent session-id change held

`UndertowSessionProbeTest`, an embedded server with `InMemorySessionManager`, 8 threads, 50 rounds. Every body logs in, then sends logout, `changeSessionId`, an attribute write and a read with the same cookie at once. 5 runs of 400 bodies each: 208 to 215 logouts answered and 212 to 230 id changes per run. After an answered logout, neither the old cookie nor a cookie handed out by the concurrent id change reached the session (0 in all runs), no read returned another user, and no request failed. No detector reported.

This section covers only that race. It says nothing about the rest of Undertow's session handling.

## async-test-lib

No new defect. The check on Undertow came from the probe's own assertions: its handlers run on server threads, and no detector had anything to say about them.

## Not verified

- JDK 27 on Windows, one JVM.
- Weld: SE only, no interceptors, decorators, passivating scopes or a servlet container.
- Undertow: no servlet deployment, no persistent or distributed sessions, HTTP/1.1 on loopback only.
