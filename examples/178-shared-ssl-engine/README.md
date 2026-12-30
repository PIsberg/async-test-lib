# Example 178: Shared SSLEngine

**Detector**: `SharedSslEngineDetector` (`DetectorType.SHARED_SSL_ENGINE`), [entry 175 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#175-shared-sslengine)

## The bug

```java
engine.wrap(message, record);
outbound.add(record.flip());   // another thread's record may be here first
```

TLS numbers its records. The peer decrypts each one with the number it expects next. When two threads
wrap, the engine gives their records the numbers 7 and 8. If the thread with number 8 reaches the queue
first, the peer cannot decrypt it, answers `bad_record_mac` and ends the connection. The engine takes a
lock inside `wrap`, and by then the call is over.

Two threads that wrapped 20,000 messages each broke the connection in 6 of 6 runs, after 127 to 11,775
records. With the lock below, every record arrived in every run.

## The fix

```java
synchronized (engine) {
    engine.wrap(message, record);
    outbound.add(record.flip());
}
```

The lock covers the call and the queue. A thread that unwraps does not need it: `SSLEngine` allows one
thread per direction. A busy connection therefore uses two lock objects, one per direction, and not the
engine's own monitor as here.

## What the detector reports

One finding per direction, High: how many threads called `wrap`, or `unwrap`, and which. With the agent
attached (`collections=true`) the calls are recorded without the lines that name the detector.

## Watch it fail

`messagesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a finding
fails the test. In the `send` method of `TlsSenderTest`, change `sender.sendInOrder` to `sender.send`
and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/178-shared-ssl-engine/pom.xml test
```
