package se.deversity.asynctest.example;

/** A plugin's class loader, as another plugin sees it. */
public interface Plugin {

    void dependsOn(Plugin other);

    Class<?> loadClass(String name) throws ClassNotFoundException;
}
