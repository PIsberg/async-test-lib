# Apache Dubbo 3.3.7: a caller interrupted while waiting for an `actives` slot keeps waiting and loses the interrupt

Build: `org.apache.dubbo:dubbo` 3.3.7 (latest on Maven Central, lastUpdated 2026-11-07), provider and consumer in one JVM over a direct url (`dubbo://127.0.0.1:20891`, registry `N/A`), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/dubbo](../probes/dubbo). Agent: `includes=com.example;org.apache.dubbo`, alone and with `fields=true;collections=true`.

Picked for severity: the RPC framework behind many Java service meshes; a lost or crossed reply, a duplicated first-use proxy or a hang on shutdown would hit every consumer. The first probes went at those; they were clean. The one defect is the consumer-side concurrency limit.

## Result

One defect, low severity: `ActiveLimitFilter.invoke` (dubbo-rpc-api, line 64) catches `InterruptedException` from `rpcStatus.wait(remain)` with `// ignore`. A thread that is interrupted while it waits for a free slot (`actives=N` on the consumer, counted per method) is not released: it stays blocked until a slot frees or the call timeout passes, then runs the call as if nothing happened, and its interrupt flag is gone.

| Probe | Setup | Result |
|---|---|---|
| `Stress` | 16 threads x 500 echo and add, unique arguments, one shared proxy | 8,000 of 8,000 right |
| `Stress` | 16 x 500, a per-call attachment set right before each call, server echoes it | 8,000 of 8,000 own attachment |
| `Stress` | 16 x 500 `CompletableFuture`-returning calls | 8,000 of 8,000 right |
| `Stress` | 16 threads first-use of `ExtensionLoader` (`getExtension("random")`, adaptive) | 2 identities, as expected |
| `Stress` | `DubboBootstrap.stop()` with 16 threads calling in a loop (592,614 calls ok) | every thread ended with one `RpcException`, none hung, none got a wrong reply; stop took 10.0 s |
| `FirstUse` | 16 threads call `get()` on one fresh `ReferenceConfig`, 5 rounds | 1 distinct proxy per round, 0 errors |
| `CallTest` | 8 workers x 200 rounds, echo + attachment + async on one proxy | 1,600 of 1,600 right, three agent modes |
| `ActiveInterrupt` | `actives=1`; a holder call keeps the slot 3,000 ms; a second caller is interrupted at 200 ms | unpatched: caller blocked 2,723 ms, returned `slow:w`, flag false. Patched: 202 ms, `RpcException`, flag true |
| `InterruptTest` | 4 workers x 5 rounds, `actives=1`, each worker interrupted 50 ms in | 13 to 16 of 20 interrupted calls ran to completion (agent off 16, default 16, `fields=true` 13), 4 to 7 honoured |

Patch (control, `probes/dubbo/patched/.../ActiveLimitFilter.java`, put ahead of the jar on the classpath): in the catch, `Thread.currentThread().interrupt()` and throw an `RpcException`. `AbstractInvoker` (line 294) and `AbstractDirectory` (line 235) already do exactly that for the same exception. Run: `ActiveInterrupt` goes from 2,723 ms to 202 ms.

Read, not run: `HeaderExchangeChannel.close(int timeout)` (dubbo-remoting-api, line 199) catches `InterruptedException` in its drain loop (`Thread.sleep(10)` while futures are pending) and only logs, so a thread interrupted during graceful close keeps looping until the futures drain or the timeout passes. `LockUtils` and `ReferenceConfig` restore the flag. I did not provoke the close case.

Also tried and clean: `ExtensionLoader.getExtensionClasses` double-checked load under a lock; `RpcStatus.beginCount` CAS loop; a provider `executes=1` rejection does not leak the consumer slot (3 of 3 rejections, the next call ran at once), so upstream #16455 is another path.

## Upstream search

`gh search issues --repo apache/dubbo` for "ActiveLimitFilter", "ActiveLimitFilter interrupt", "InterruptedException ignore", "actives wait interrupted": nothing about the swallowed interrupt. Related but different: #16455 (open, active counts leak on downstream limit exceptions, PRs #16456 and #16461), #9566 (open, consumer actives cannot work). Not known upstream as far as I found.

Reported upstream on 2026-12-07 as [apache/dubbo#16681](https://github.com/apache/dubbo/issues/16681), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`InterruptTest` and `CallTest`, `detectAll = true`, 8 workers x 200 rounds and 4 x 5.

| Agent | Replies right | Reported |
|---|---|---|
| off | 1,600 of 1,600 | nothing about Dubbo (the test's own bare catch is reported) |
| default | 1,600 of 1,600 | `AtomicityValidator` PROMPT on per-call objects (`RpcInvocation`, `Request`, `AppResponse`, `RpcServiceContext`); no report of `ActiveLimitFilter.invoke:64` |
| `fields=true;collections=true` | 1,600 of 1,600 | `InterruptMonitor` and `InterruptSwallowingDetector`, both FACT, naming `ActiveLimitFilter.invoke:64`; also the same two on `HashedWheelTimer.start:334` and `waitForNextTick:546` (PROMPT); `NonAtomicConcurrentMapUpdateDetector` PROMPT on `ExtensionDirector.extensionScopeMap` (get then put of an equal value, benign); `ThreadLeakDetector` VERDICT on `dubbo-future-timeout-thread-1` |

The default agent not reporting the interrupt catch is the documented preset, so no issue. The `AtomicityValidator` prompts are the per-call-object shape of #1871 (comment drafted). The `ThreadLeakDetector` VERDICT is the process-wide daemon timer thread that `DefaultFuture` starts lazily (`GlobalResourceInitializer`, daemon `NamedThreadFactory`): the shape of open #1963 (comment drafted).

## Running it

```bash
cd async-findings/probes/dubbo
export JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"; export PATH="$JAVA_HOME/bin:$PATH"
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Stress
java -cp "$CP" com.example.FirstUse
java -cp "$CP" com.example.ActiveInterrupt                 # waiter blocked ~2.7 s, flag false
mkdir -p target/patched && javac -d target/patched -cp "$CP" patched/org/apache/dubbo/rpc/filter/ActiveLimitFilter.java
java -cp "target/patched;$CP" com.example.ActiveInterrupt  # waiter freed at ~0.2 s, flag true
mvn -B test                                                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- A registry (Nacos, ZooKeeper), the Triple protocol, cluster fault tolerance beyond one provider (failover, forking), provider-side `executes` with interrupts, the `HeaderExchangeChannel.close` case above, the Spring Boot starter, Linux, async-test-lib main.
- Whether the 10.0 s `stop()` under load is the graceful-shutdown wait by design; I did not check.
