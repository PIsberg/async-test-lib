# Example 150: Process Stream Starvation

**Detector**: `ProcessStreamStarvationDetector` (`DetectorType.PROCESS_STREAM_STARVATION`), [entry 147 in the catalog](../../docs/detector-catalog/12-futures-scale-structured.md#147-process-stream-starvation)

## The bug

```java
Process tool = new ProcessBuilder(command).redirectErrorStream(true).start();
tool.waitFor();                                       // waits for the tool to end
return new String(tool.getInputStream().readAllBytes(), UTF_8);   // too late
```

A child process writes its output into a pipe that holds a few kilobytes on Windows and 64 KiB on
Linux. When the pipe is full the child blocks until somebody reads. Here nobody reads until the
child has ended, so the two wait for each other.

`java -version` prints a few hundred bytes and the code above works. The first command that prints
more than the pipe holds hangs it.

## The fix

```java
Future<String> output = drain.submit(() ->
        new String(tool.getInputStream().readAllBytes(), UTF_8));   // reads while we wait
tool.waitFor();
return output.get();
```

If you do not need the output, redirect it: `Redirect.DISCARD`, a file, or `INHERIT`. An output that
is not a pipe cannot fill.

## What the detector reports

One finding, Medium: `waitFor()` was called while an output pipe had no reader. It is reported on
the quiet command too, where nothing hung, which is the point.

| Test | What it shows |
|---|---|
| `waitingFirstPassesOnAQuietCommand` | the bug passes an ordinary test |
| `waitingBeforeReading_isDetected` | the same sequence, recorded, is reported |
| `drainingOnAnotherThread_isClean` | the fix is silent |
| `discardedOutput_isClean` | a redirected output is silent |

With the agent attached (`collections=true`) nothing needs recording: starting the process, waiting
for it and taking its streams are all seen. Without it, record the start as well (`recordStarted`).
On Linux a stderr merged into stdout still looks like a pipe, and only the `ProcessBuilder` says
otherwise.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/150-process-stream-starvation/pom.xml test
```
