package se.deversity.asynctest.example;

/** The fix: registered, and every superclass of it is the JDK's. A load locks the one class name. */
public final class ParallelPluginLoader extends ClassLoader implements Plugin {

    static {
        ClassLoader.registerAsParallelCapable();
    }

    private final String prefix;
    private volatile Plugin dependency;

    public ParallelPluginLoader(String prefix) {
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
