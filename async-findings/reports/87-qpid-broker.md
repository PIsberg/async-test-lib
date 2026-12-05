# 87. Apache Qpid Broker-J 10.1.1: a transaction commits although the broker rejected messages in it (high)

Build: `org.apache.qpid:qpid-broker-core` and its AMQP 1.0, memory store and Derby store plugins **10.1.1**, `org.apache.qpid:qpid-jms-client` **2.11.0** (both the latest releases on Maven Central, read from `maven-metadata.xml`), `org.apache.artemis` 2.57.0 for the comparison. async-test-lib and async-test-agent 1.15.0 from Maven Central. JDK 21.0.13.1, Windows 11. Probe: [`probes/qpid-broker/`](../probes/qpid-broker/). Agent: default options with `includes=com.example;org.apache.qpid.server`; `fields=true;collections=true` where stated.

Picked for severity: a message broker is trusted to keep a committed transaction whole.

## Result

A transacted JMS session with the client's default options. The broker refuses some of the messages; `send()` returns, `commit()` returns, and the refused messages are gone ([`RejectInTx.java`](../probes/qpid-broker/src/main/java/com/example/RejectInTx.java)). Without an `ExceptionListener` the client reports nothing: it logs the refusal at DEBUG. With one, it receives the error on another thread while `commit()` still returns normally.

| One transaction | `commit()` | Delivered | With the patch |
|---|---|---|---|
| 10 messages to a queue that holds 5 (`overflowPolicy` `REJECT`) | returns | 5 of 10 | throws, 0 delivered |
| 1 message to an unbounded queue, 6 to that capped queue | returns | the 1, and 5 of 6 | throws, nothing delivered |
| 1 message to a queue, 1 to a queue that does not exist (anonymous producer) | returns | the first only | throws, nothing delivered |
| 10 persistent messages (the JMS default) to a durable queue on a memory store virtual host | returns | **0 of 10** | throws, 0 delivered |

The first three rows were the same on the memory store and the Derby store. The fourth applies to the memory store only, and the same sends outside a transaction throw `Non-durable message store cannot accept durable message`.

Under async-test-lib, 400 transactions that each posted a debit and a credit all committed: **400 debits arrived and 50 credits**, the credit queue holding 50.

Two client options change the outcome:

| Client option | Capped queue | Missing queue | Durable queue, memory store |
|---|---|---|---|
| `jms.forceSyncSend=true` | `send()` throws | `send()` throws | `send()` throws |
| `jms.presettlePolicy.presettleTransactedProducers=true` | `commit()` throws | `commit()` throws | `commit()` still returns, 0 delivered |

The same client against ActiveMQ Artemis 2.57.0, an address that holds 5 messages with the `FAIL` policy, 10 transacted sends: `commit()` threw `TransactionRolledBackException` and nothing was delivered ([`ArtemisReject.java`](../probes/qpid-broker/artemis-broker/src/main/java/com/example/ArtemisReject.java)).

## Cause

Confirmed by patch. `StandardReceivingLinkEndpoint.receiveDelivery` answers a message it cannot accept with a `Rejected` outcome, but marks the local transaction rollback-only only if the delivery was sent pre-settled (for an unroutable message) or if an exception left the method. qpid-jms sends transacted messages unsettled and without waiting, so the broker accepts the later discharge. The non-durable store check never marks the transaction. With [`rollbackonly.py`](../probes/qpid-broker/patch/rollbackonly.py), which marks the transaction whenever the outcome is `Rejected`, every row above throws on `commit()` and delivers nothing, and the conservation run still lost and duplicated nothing (269,917 messages).

The client has a part as well: an asynchronous send that fails inside a transaction goes to the `ExceptionListener` and does not fail the transaction (read in `AmqpFixedProducer` and `JmsConnection.onAsyncException`, 2.11.0; not patched). Whether AMQP 1.0 obliges the broker to fail the discharge after an unsettled rejection was not established. A change on either side would close the gap.

## Upstream search

Searched the QPID and QPIDJMS projects in the Apache JIRA on 2026-12-05.

- [QPIDJMS-349](https://issues.apache.org/jira/browse/QPIDJMS-349), open since 2017-12-07, describes the third row (anonymous producer, destination that does not exist) and says it can lose messages.
- [QPID-7585](https://issues.apache.org/jira/browse/QPID-7585) (open) and [QPID-8062](https://issues.apache.org/jira/browse/QPID-8062) (closed) concern pre-settled transfers, which the broker does handle for unroutable messages.
- No ticket found that names the queue depth limit or the memory store rows. The search was by text and may have missed one.

The `main` branch of apache/qpid-broker-j had the same two `setRollbackOnly` conditions on that day (read, not built). Nothing was filed or commented upstream.

## What held

| Check | Runs | Result |
|---|---|---|
| 6 transacted producers and 6 transacted consumers that commit, roll back and drop connections at random ([`Conserve.java`](../probes/qpid-broker/src/main/java/com/example/Conserve.java)) | 40 s each: standard, priority, sorted and grouped queues, memory store (226,485, 191,044, 190,050 and 30,482 committed sends) | 0 lost, 0 consumed twice, 0 seen without a commit; no message group held by two consumers |
| the same on the Derby store | 60 s, 85,545 committed sends | 0 lost, 0 twice |
| the same with the broker stopped and started 3 times | 60 s, 81,871 messages in commits that returned, 29 more in commits cut off | all 81,871 consumed; 3 of the 29 also arrived |
| last value, ring and reject queues under 8 concurrent producers ([`Bounded.java`](../probes/qpid-broker/src/main/java/com/example/Bounded.java)) | 30 rounds each | 0 wrong; the reject queue never held more than its limit |

A trap met on the way: on a disk more than 90 per cent full, as on this machine, a Derby store virtual host stops granting producers credit, and `send()` waits without a timeout. The broker logs `VHT-1006` at INFO. That is documented flow control, not counted; the Derby runs set `store.filesystem.maxUsagePercent=100`.

## async-test-lib

[`QpidProbeTest.java`](../probes/qpid-broker/src/test/java/com/example/QpidProbeTest.java): 8 threads, 50 rounds, embedded broker, memory store.

| | agent off | agent, default options (2 runs) | agent, `fields=true;collections=true` | agent, default options, `detectAll` |
|---|---|---|---|---|
| debits / credits after 400 committed transfers | 400 / 50 | 400 / 50 | 400 / 50 | 400 / 50 |
| one queue, 320 committed messages: consumed, twice | 320, 0 | 320, 0 | 320, 0 | 320, 0 |
| detectors that reported | none | none | none | `VirtualThreadPinningDetector` |

The assertion after the `@AsyncTest` catches the defect, with or without the agent; it needs no concurrency, and no detector is expected to name it. `VirtualThreadPinningDetector` records pinned workers; on this JDK a client that waits inside `synchronized` pins, and the individual sites were not checked.

## Running it

```bash
cd async-findings/probes/qpid-broker          # JAVA_HOME must be a JDK 21
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java"
CP="target/classes;$(cat target/cp.txt)"          # ':' instead of ';' on Linux
$J -cp "$CP" com.example.RejectInTx               # the finding; -Dsync=true, -Dpresettle=true, -Dlistener=true
$J -Dstore=Derby -Dstore.filesystem.maxUsagePercent=100 -cp "$CP" com.example.RejectInTx
$J -cp "$CP" com.example.Conserve                 # -Dqueue=priority|sorted|grouped; Derby: -Drestart=true
$J -cp "$CP" com.example.Bounded
# patch: python -I patch/rollbackonly.py <StandardReceivingLinkEndpoint.java of 10.1.1> target/patch-src
#        javac -proc:none -cp "$CP" -d target/patch-classes target/patch-src/StandardReceivingLinkEndpoint.java
#        and put target/patch-classes first on the class path
mvn test -Dprobe.agent=                           # @AsyncTest, agent off; plain mvn test for default agent options
cd artemis-broker && mvn compile dependency:3.11.0:build-classpath -Dmdep.outputFile=target/cp.txt
$J -cp "target/classes;$(cat target/cp.txt)" com.example.ArtemisReject
```

## Not verified

- Linux and macOS.
- Releases other than 10.1.1 and 2.11.0.
- AMQP 0-8, 0-9-1 and 0-10 clients, XA transactions, the BDB and JDBC stores, high availability.
- Other causes of a rejection (access control, message size).
- Broker restarts other than a clean stop: no process was killed.
