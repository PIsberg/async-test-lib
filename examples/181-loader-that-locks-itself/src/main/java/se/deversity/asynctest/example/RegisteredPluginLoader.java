package se.deversity.asynctest.example;

/** The fix that does nothing: the superclass is not registered, so this one is refused. */
public final class RegisteredPluginLoader extends PluginLoader {

    /** What the JDK answered. */
    public static final boolean ACCEPTED = ClassLoader.registerAsParallelCapable();

    public RegisteredPluginLoader(String prefix) {
        super(prefix);
    }
}
