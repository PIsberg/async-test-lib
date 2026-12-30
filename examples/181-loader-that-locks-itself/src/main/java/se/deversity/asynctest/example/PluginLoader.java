package se.deversity.asynctest.example;

/**
 * Loads the classes of one plugin, and asks another plugin's loader for the rest.
 *
 * <p>The bug: it is not registered as parallel capable, so {@code loadClass} holds this whole loader while
 * {@link #findClass} waits for the other one.
 */
public class PluginLoader extends ClassLoader implements Plugin {

    private final String prefix;
    private volatile Plugin dependency;

    public PluginLoader(String prefix) {
        super(null);
        this.prefix = prefix;
    }

    @Override
    public void dependsOn(Plugin other) {
        this.dependency = other;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        Plugin other = dependency;
        if (other == null || name.startsWith(prefix)) {
            throw new ClassNotFoundException(name); // this example has no class files
        }
        return other.loadClass(name);
    }
}
