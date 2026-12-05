package se.deversity.asynctest.agent;

import java.net.URL;
import java.net.URLClassLoader;

/**
 * Child entry point for {@link AgentJarPremainIT}: loads {@code com.example.isolated.IsolatedBean}
 * through a loader that cannot see the library, the way a plugin host or a code generator isolates
 * its classes (Apache Paimon's {@code ComponentClassLoader}), and runs it (#1833).
 *
 * <p>Not a test class, so Surefire, Failsafe and Gradle all ignore it during discovery.
 */
public final class IsolatedLoaderChildMain {

    /** Printed on stdout once the isolated class has run. */
    static final String MARKER = "isolated-class-ran=";

    private IsolatedLoaderChildMain() {}

    public static void main(String[] args) throws Exception {
        URL classes = IsolatedLoaderChildMain.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader isolated = new URLClassLoader(new URL[] {classes},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> bean = Class.forName("com.example.isolated.IsolatedBean", true, isolated);
            Object instance = bean.getConstructor().newInstance();
            System.out.println(MARKER + bean.getMethod("run").invoke(instance));
        }
    }
}
