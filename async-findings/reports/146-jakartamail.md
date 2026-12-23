# Angus Mail 2.0.5: IdleManager.stop() called before the select task starts is lost (select thread leaks, manager keeps accepting watch)

Build: `org.eclipse.angus:angus-mail` 2.0.5 (latest stable on Maven Central; 2.1.0-M1 is a milestone, not used) with `jakarta.mail-api` from its dependency tree, against GreenMail 2.1.16 (embedded SMTP and IMAP server), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/jakartamail](../probes/jakartamail). Agent: `includes=com.example;org.eclipse.angus.mail;jakarta.mail`, alone and with `fields=true;collections=true`.

Picked for severity: the standard Java mail client; `IdleManager` is the documented way to watch many IMAP folders on a few threads, and a stop that is silently ignored leaves a thread and a selector running for the life of the JVM.

## Result

One defect, confirmed by a patch. `IdleManager.select()` (line 240 in 2.0.5) starts with `die = false;`. The constructor only submits that task to the executor, so a `stop()` that runs before the executor thread reaches the task sets `die = true` and the task then overwrites it. `selector.wakeup()` from `stop()` makes the first `select()` return, the loop condition `!die` is true again, and the thread blocks in `Selector.select()` forever. `isRunning()` stays true, `watch()` accepts folders afterwards, and the selector is never closed.

| Probe | Setup | Result |
|---|---|---|
| `IdleStop` (no server) | `new IdleManager(session, executor)` then `stop()` at once; executor starts the task 300 ms late; 5 runs | 5 of 5 still running 700 ms later |
| `IdleStop` | single-thread pool whose worker is busy for 300 ms (a shared pool under load); 5 runs | 5 of 5 still running |
| `IdleStop` | executor that starts a new thread per task, no delay; 50 runs | 50 of 50 still running: `stop()` right after the constructor always beats the thread start |
| `IdleStop` with the patch | same three setups | 0 of 5, 0 of 5 running (delay and busy); the no-delay setup was not re-run patched |

Patch (one line, [IdleManager-stop.patch](../probes/jakartamail/IdleManager-stop.patch)): remove `die = false;` from `select()`. `die` is a `volatile boolean` that is already `false` when the field is initialised; the only other writers are `stop()` and the `finally` of `select()`. Compiled the patched class from the sources jar and put it ahead of the library on the class path; the patched control passes. Not checked: whether a manager is meant to be restartable (nothing in the 2.0.5 sources restarts `select()`; the `finally` sets `die = true` and closes the selector).

Clean areas, run and read:

| Probe | Setup | Result |
|---|---|---|
| `SharedStore` | one `IMAPStore` shared by 8 threads x 50 open, read 20 messages (subject and body must match), close; pool size 1 | 8,000 of 8,000 right |
| `SharedStore` | 16 threads x 50, pool size 4 | 16,000 of 16,000 right |
| `MimeShare` | 200 rounds, 16 threads read one unparsed multipart `MimeMessage` (getContent, writeTo, getInputStream, headers) | 0 wrong, 0 exceptions |
| `IdleEvents` | one `IdleManager`, 8 folders on 8 users, 20 delivered messages each | 160 of 160 `messagesAdded`, manager stops cleanly |
| `SmtpSharedTest` | 8 workers x 60 `Transport.send` | 480 sent, 480 stored (agent off, default, fields) |
| `Expunge` | shared open folder with a second connection deleting and expunging | not usable: GreenMail 2.1.16 throws `IllegalStateException: Need to do this properly` in `ImapSessionFolder.getExpunged` on NOOP, so every reader got `FolderClosedException`; a server limit, no Angus result |

Read, not provoked: every `catch (InterruptedException)` in angus-mail 2.0.5 and jakarta.mail-api 2.1.5 restores the flag or throws (IMAPStore 1197, 2061, 2114, 2154; IMAPFolder 3180, 3230, 3362; WriteTimeoutSocket 473 sets it in `finally`), except `EventQueue.run` ("just die", the worker thread's own stop command, by design). `EventQueue.run` reads `q` outside the lock, so on an executor that starts tasks late, a terminate followed by an enqueue could leave two tasks on one queue; not reproduced.

## Upstream search

`gh search issues --repo eclipse-ee4j/angus-mail` for IdleManager, stop idle, EventQueue; `jakartaee/mail-api` for IdleManager stop. Nothing about stop-before-start. Related but different, all open: #159 (watch() returns before IDLE is established), #193 (ConnectionPool and IdleManager produce StoreClosedException), #196 (FolderClosedException not propagated in IdleManager), #176 (IMAP idle timeout). Nothing filed upstream and not contacted.

Reported upstream on 2026-12-07 as [eclipse-ee4j/angus-mail#262](https://github.com/eclipse-ee4j/angus-mail/issues/262), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`IdleStopTest`: 8 workers, 10 rounds, each creates an `IdleManager` on an executor that starts the task 50 ms late, calls `stop()`, and checks `isRunning()` 300 ms later; `detectAll = true`; 80 of 80 still running in every configuration.

| Agent | Reported |
|---|---|
| off | `ThreadLeakDetector` VERDICT, 80 findings "idle-late: Thread started but never terminated (still alive)"; `InterruptMonitor` and `InterruptSwallowingDetector` PROMPT on the test's own sleep catch |
| default | nothing about the leaked threads; 3 runs, same (`AtomicityValidator` PROMPT in the SMTP test of the same run) |
| `fields=true;collections=true` | the same `ThreadLeakDetector` 80 findings and interrupt PROMPTs as agent off |

So the leak is found as "a thread never ended" with the agent off and with fields and collections, never as a lost `stop()`, and the default agent is silent. Draft: [jakartamail-issue-1.md](../drafts/jakartamail-issue-1.md). `SmtpSharedTest` (the 8 x 60 `Transport.send` run, no defect) reported nothing with agent off, an `AtomicityValidator` PROMPT with the default agent (the #1871 shape, no comment added) and `AtomicityValidator` plus `SharedCollectionDetector` PROMPTs with fields and collections. Main was not run.

## Running it

```bash
cd async-findings/probes/jakartamail
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dmode=delay -Ddelay=300 -Druns=5 -cp "$CP" com.example.IdleStop     # mode=busy for the pool variant
java -Dthreads=16 -Dpool=4 -cp "$CP" com.example.SharedStore
java -cp "$CP" com.example.MimeShare
java -Dboxes=8 -Dper=20 -cp "$CP" com.example.IdleEvents
mvn -B test -Dtest=IdleStopTest                  # add -Dprobe.agent= to run without the agent
```

The patched control: compile the patched `IdleManager` into a directory and put it first on the class path.

## Not verified

- IMAP over TLS, POP3, a real server (Dovecot, Exchange), `IMAPFolder.idle()` (blocking form) racing with other folder calls, `mail.imap.connectionpoolsize` leak accounting after errors, interrupts during socket reads (read only), virtual threads, Linux, async-test-lib main.
