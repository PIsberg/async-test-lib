# Example 166: Virtual Thread Native Carrier Hold

**Detector**: `VirtualThreadNativeCarrierHoldDetector` (`DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD`), [entry 163 in the catalog](../../docs/detector-catalog/13-lifecycle-and-io.md#163-virtual-thread-native-carrier-hold)

## The bug

```java
public byte[] getDirect(String key) {
    return store.get(key);          // a JNI or FFM call that waits in the kernel
}
```

A virtual thread that blocks in Java parks and gives its carrier thread to somebody else. One that
blocks inside native code cannot, so it keeps the carrier for the whole call. With as many of these
calls running as there are carriers, one per processor by default, every other virtual thread waits.

The JDK's own `jdk.VirtualThreadPinned` event says nothing here. It is sent when a virtual thread
tries to park and cannot, and this one never tried.

## The fix

```java
return nativePool.submit(() -> store.get(key)).get();     // a small pool of platform threads
```

The virtual thread waits for the `Future`, which parks it. The size of the pool also limits how many
native calls run at once.

## What the detector reports

| Finding | Severity | When | Shown by |
|---|---|---|---|
| `nativeCarrierExhaustion` | High | as many long calls ran at once as there are carriers | `getDirect_fromManyVirtualThreadsExhaustsTheCarriers` |
| `longNativeHold` | Medium | a native call on a virtual thread took 10 ms or more | `getDirect_holdsTheCarrier` |
| `repeatedNativeHolds` | Low | calls of 2 to 10 ms came back at least 10 times | not in this example |

In a run of several rounds, `longNativeHold` has to show up in at least two of them, so loading a
library once is not reported. Calls on platform threads are ignored.

The `NativeStore` in the test sleeps for 30 ms between the two recording calls. A real sleep does
park. It stands for a binding that waits in the kernel, which a portable test cannot do.

With the agent attached (`collections=true`) calls to `native` methods and FFM downcalls are timed
without recording.

## Watch it fail

`readsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a
finding fails the test. In the `readFor` method of `StoreClientTest`, change `client.get("k")` to
`client.getDirect("k")` and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/166-virtual-thread-native-carrier-hold/pom.xml test
```
