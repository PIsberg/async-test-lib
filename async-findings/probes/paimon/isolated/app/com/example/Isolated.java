package com.example;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

/** A plugin loader that sees the JDK and its own directory only, as a plugin host or a code generator does. */
public class Isolated {
    public static void main(String[] args) throws Exception {
        try (URLClassLoader plugin = new URLClassLoader(new URL[] {Path.of(args[0]).toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            ((Runnable) plugin.loadClass("com.example.iso.Widget").getConstructor().newInstance()).run();
        }
    }
}
