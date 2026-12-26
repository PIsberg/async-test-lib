# Example 160: NIO Selector Concurrency

**Detector**: `NioSelectorConcurrencyDetector` (`DetectorType.NIO_SELECTOR_CONCURRENCY`), [entry 157 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#157-nio-selector-concurrency)

## The bug

```java
// on a request thread, while the event loop is inside selector.select(500)
source.register(selector, SelectionKey.OP_READ);
```

The call returns at once (JDK 11 and later), but the `select` in progress does not know about the
new channel. Data that is already waiting on it is not read until the loop wakes for some other
reason, here its 500 ms timeout.

Reading `selectedKeys()` from outside the loop is a second mistake with the same cause. A selector
may be shared between threads. Its key sets may not.

## The fix

```java
tasks.add(register);       // the loop does the registering
selector.wakeup();         // and is woken to do it
```

After each `select` the loop runs what is in the queue, so every channel is registered on the loop's
own thread.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `registerWithoutWakeup` | High | a channel was registered from outside the loop, with no `wakeup()` after it | `directRegistration_isReported` |
| `keySetRace` | High | one thread used the key set while another selected, with no lock in common | `keySetReadOffTheLoop_isReported` |
| `unclosedSelector` | Medium | a selector opened in the round was still open at its end | not in this example |

The first two are judged on what the threads did in a round, not on whether they collided.
`queuedRegistration_isSilentAndPrompt` also checks the effect of the fix: the byte arrives before
the loop's timeout.

With the agent attached (`collections=true`) the selector calls are seen without recording.

## Watch it fail

`watchesUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a
finding fails the test. In the `shared()` method of `EventLoopTest`, change `EventLoop.queued` to
`EventLoop.direct` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/160-nio-selector-concurrency/pom.xml test
```
