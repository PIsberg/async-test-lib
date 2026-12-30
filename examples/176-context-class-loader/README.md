# Example 176: Context Class Loader

**Detector**: `ThreadContextClassLoaderLeakDetector` (`DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK`), [entry 173 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#173-thread-context-classloader-leak)

## The bug

```java
Thread.currentThread().setContextClassLoader(plugin);
return work.get();   // and the thread goes back to the pool like this
```

The context class loader is a setting of the thread. The pool hands the thread to the next task with the
plugin's loader still in place. Whatever that task finds through `ServiceLoader`, JDBC, JNDI, XML or
logging now comes from the plugin. When the plugin is unloaded, the idle pool thread still holds its
class loader, and with it every class the plugin had.

## The fix

```java
Thread thread = Thread.currentThread();
ClassLoader before = thread.getContextClassLoader();
thread.setContextClassLoader(plugin);
try {
    return work.get();
} finally {
    thread.setContextClassLoader(before);
}
```

## What the detector reports

One finding, High: the task, how often it was seen, the class loader it found and the one it left. The
detector reads the loader before and after the test body, so the third part of the test records nothing.
With the agent attached (`collections=true`) every task handed to an executor is watched too, and the
finding names the line that called `setContextClassLoader`.

`runAndForget_isSeenByTheNextTask` shows the effect without the detector: a second task on the same pool
thread finds the plugin's class loader.

## Watch it fail

`pluginsUnderTheRunner` runs the fixed code under `@AsyncTest` with `failOn = FailOn.HIGH`, so a finding
fails the test. In the `run` method of `PluginRunnerTest`, change `runner.run` to `runner.runAndForget`
and run it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/176-context-class-loader/pom.xml test
```
