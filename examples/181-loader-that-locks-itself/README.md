# Example 181: Loader That Locks Itself

**Detector**: `NonParallelCapableClassLoaderDetector` (`DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER`), [entry 178 in the catalog](../../docs/detector-catalog/14-synchronizers-and-executors.md#178-non-parallel-capable-classloader)

## The bug

```java
public class PluginLoader extends ClassLoader {
    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        if (dependency == null || name.startsWith(prefix)) {
            throw new ClassNotFoundException(name);
        }
        return dependency.loadClass(name);
    }
}
```

`loadClass` locks before it calls `findClass`. In a loader that is registered as parallel capable the lock
belongs to the one class name. In any other it is the loader itself. Two plugins that depend on each other
then deadlock: one thread holds the first loader and wants the second, another the reverse.

## The fix

```java
public final class RegisteredPluginLoader extends PluginLoader {
    static { ClassLoader.registerAsParallelCapable(); }
}
```

That alone does nothing here: the call returns `false` as long as `PluginLoader`, its superclass, is not
registered. Each class down from the JDK's has to do it, so `ParallelPluginLoader` in this example extends
`ClassLoader` directly.

## What the detector reports

One finding for each kind of loader: Medium when two or more threads loaded with it, High when two loaders
were seen calling into each other with their locks held, with both places. The deadlock itself need not
happen: one thread that goes each way once is enough. With the agent attached (`collections=true`) nothing
has to be recorded.

`twoPluginsDeadlock` shows the real thing without the detector.

## Watch it fail

`pluginsUnderTheRunner` runs the registered loader under `@AsyncTest` with `failOn = FailOn.MEDIUM`, so a
finding fails the test. In the `newLoader` method of `PluginLoaderTest`, return a `PluginLoader` and run
it again.

## Run it

From the repository root. The first command builds the library this example tests against, once:

```bash
mvn install -DskipTests -Dlicense.mock.mode=true
mvn -f examples/181-loader-that-locks-itself/pom.xml test
```
