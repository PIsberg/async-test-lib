# UnboundID LDAP SDK 7.0.6: clean. Apache MINA SSHD 2.20.1: two lost interrupts, and a FACT-tier false positive in async-test-lib [#1725]

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. unboundid-ldapsdk 7.0.6 and sshd-core 2.20.1 (newest 2.x; 3.0.0 is at milestone) from Maven Central metadata, read 2026-12-02. Probes `unboundid/` and `sshd/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode, each against an in-process server.

Both were picked for severity: a concurrency defect here would mean a wrong password accepted, a pooled connection keeping another user's identity, or one session reading another's output.

## UnboundID LDAP SDK: invariants held

`LdapPoolProbeTest` (6 x 100 = 600 bodies): a shared `LDAPConnectionPool` of 3 and a shared `LDAPConnection`. Every search returned the asked-for entry, `bindAndRevertAuthentication` accepted the right password and never a wrong one, 0 pooled connections answered "Who am I" with a user DN, nothing threw. Two runs.

| Detector | Reading |
|---|---|
| ThreadLeakDetector, VERDICT, HIGH, on "Connection reader" threads | Not a leak. The pool and the shared connection are class-scoped and closed in `@AfterAll`; the detector looks after `@AfterEach`. After closing both, 0 reader threads were alive (4 before). The same lifetime mismatch as report [03](03-jetty-qtp.md). |
| BlockingQueueDetector, AtomicityValidator, AtomicNonAtomicUpdateDetector, PROMPT | Not investigated. |

Observed, not a defect: the pool of 3 under 6 threads made 483 connections in 600 bodies, because it creates one when all are checked out and closes it on return.

## Apache MINA SSHD: invariants held

`SshdProbeTest` (6 x 20 = 120 bodies): one server and one shared client; per body a login, a command, a command on one shared session, and a login with another user's password. Every command returned its own output under its own user, 0 wrong passwords authenticated, nothing threw.

## SSHD drops interrupts [medium]

Found by InterruptMonitor and InterruptSwallowingDetector (FACT), and reproduced by `sshd/plain/LostInterrupt.java` with SSHD only, 5 of 5 runs:

| Call, interrupted at 500 ms | Result |
|---|---|
| `ClientChannel.waitFor(CLOSED, 3000)` | returns `TIMEOUT` after 3000 ms, interrupt flag clear |
| `SshFuture.awaitUninterruptibly(3000)` | returns `false` after 3000 ms, interrupt flag clear |

From the 2.20.1 sources: `AbstractClientChannel.waitFor` logs "ignoring interrupted exception" and loops, and `DefaultSshFuture.await0` with `interruptable == false` loops. Neither sets the flag again. An uninterruptible wait may keep waiting, but the caller should still find its flag set afterwards. A thread pool that shuts down by interrupting a thread inside either call is not told; with no timeout the wait does not end until the event arrives. `ClientSessionImpl.waitFor` has the same catch shape (read, not run). Not reported upstream; four issues matched "interrupt" in apache/mina-sshd and none of their titles describes this.

## async-test-lib: SpuriousWakeupDetector false positive [#1725]

The same run produced about 715 "wait() called outside a condition-checking loop" lines at FACT tier. Every SSHD wait site read is inside a loop.

| Control | Findings |
|---|---|
| `SshFutureWaitTest`: one `DefaultAuthFuture` per body, completed by another thread | 114 of 120 (120 on the first run) |
| `BackEdgeShapeControlTest$DeadlineLast`: guarded `for(;;)`, predicate exit then deadline exit | 120 of 120 |
| `BackEdgeShapeControlTest$PredicateLast`: the same, exits swapped | 0 |
| `WaitShapeControlTest`: a guarded do/while and two loops closed by a check at the top | 0 |

The first two rows gave the same result on a build of main at 521b4091b. The trigger is the deadline test closing the loop; the reading of why is in the issue.

## Other SSHD detector output

AtomicityValidator (PROMPT) on `Poly1305Mac` fields and `AbstractSession.seqo` (written under `encodeLock` in the source; not traced further), AtomicNonAtomicUpdateDetector and MissedSignalDetector (PROMPT): not investigated. Commands returned correct output over the shared session, which a corrupted sequence number or MAC would not allow.

## What found what

The probes' invariants all held. The interrupt defect came from two FACT detectors and was right. The false positive came from a third FACT detector on the same code.

## Not verified

- JDK 27 only.
- SSHD public key authentication, SFTP, port forwarding and rekeying were not probed. UnboundID over TLS, SASL binds and referrals were not probed.

## Upstream

The interrupt finding was reported upstream on 2026-12-07 as [apache/mina-sshd#963](https://github.com/apache/mina-sshd/issues/963) with `InterruptedWaitProbeTest`; see [the upstream reports list](../upstream-reports.md).
