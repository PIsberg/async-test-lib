package com.example.agentfixture;

/** Class loaders of a plugin system (#2329): two that lock themselves and ask each other, and one that is registered. */
public final class PluginLoaders {

    private PluginLoaders() {
    }

    /** Not registered as parallel capable. It overrides {@code loadClass} too, as many do to look at home first. */
    public static final class Plain extends ClassLoader {
        private volatile ClassLoader dependency;

        public Plain(String name) {
            super(name, PluginLoaders.class.getClassLoader());
        }

        public void dependsOn(ClassLoader other) {
            this.dependency = other;
        }

        @Override
        public Class<?> loadClass(String name) throws ClassNotFoundException {
            return super.loadClass(name);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            ClassLoader other = dependency;
            if (other == null || name.startsWith(getName())) {
                throw new ClassNotFoundException(name);
            }
            return other.loadClass(name);
        }
    }

    /** Registered, so it locks one class name at a time. */
    public static final class Parallel extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        public Parallel() {
            super(PluginLoaders.class.getClassLoader());
        }
    }

    /** Asks {@code loader} for a class. {@return whether it has it} */
    public static boolean has(ClassLoader loader, String name) {
        try {
            return loader.loadClass(name) != null;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** The same through the JVM. {@return whether it has it} */
    public static boolean knows(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader) != null;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
