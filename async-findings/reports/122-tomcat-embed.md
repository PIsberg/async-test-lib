# Apache Tomcat 11.0.29 (embedded): no defect in sessions and async completion

Build: `org.apache.tomcat.embed:tomcat-embed-core` 11.0.29 (latest on Maven Central, lastUpdated 2026-11-14), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/tomcat-embed](../probes/tomcat-embed). Agent: `includes=com.example;org.apache.catalina;org.apache.coyote`, alone and with `fields=true;collections=true`.

Picked for severity: the servlet container under most Java web applications; a session or async mix-up shows one user another user's data.

## Result

No defect. Three servlets, hit by `java.net.http` clients on a loopback connector: `/own` (a value stored once per session, read back), `/shared` (one session, a distinct attribute per call, count compared at the end) and `/async` (`startAsync`, completed 0 to 2 ms later on another thread, body compared).

| Probe | Setup | Result |
|---|---|---|
| `Web` | 1 client x 20 | all right; 22 of 22 attributes |
| `Web` | 16 clients x 200 | own-session 3,200 of 3,200; async 3,200 of 3,200; shared session 3,202 of 3,202 attributes |
| `Web` | 48 clients x 100 | 4,800 of 4,800 each; 4,802 of 4,802 attributes |

No exception on any request. Session invalidation racing a request (which throws `IllegalStateException` by specification) was not tried.

## Upstream search

Not done: no defect to compare.

## async-test-lib

`WebTest`: 8 workers, 400 rounds, one shared session, one embedded server; `detectAll = true`; the final attribute count is printed.

| Agent | Attributes (expected 3,202) | Test time | Reported |
|---|---|---|---|
| off | 3,202 | 12.8 s | nothing |
| default | 3,202 | 12.7 s | nothing |
| `fields=true;collections=true` | 3,202 | 15.5 s | nothing |

Silence in all three agrees with the plain result. Main was not run.

## Running it

```bash
cd async-findings/probes/tomcat-embed
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=48 -Dper=100 -cp "$CP" com.example.Web
mvn -B test -Dtest=WebTest                      # add -Dprobe.agent= to run without the agent
```

## Not verified

- Session invalidation and expiry under load, the persistent manager, clustering, HTTP/2, WebSocket, filters and listeners, Linux, async-test-lib main.

