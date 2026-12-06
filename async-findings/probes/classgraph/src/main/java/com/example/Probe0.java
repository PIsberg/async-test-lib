package com.example;

import io.github.classgraph.ClassGraph;

public final class Probe0 {
    public static void main(String[] a) {
        try (var r = new ClassGraph().enableClasspath().enableClassInfo().scan()) {
            System.out.println("RESULT all classes " + r.getAllClasses().size() + ", classpath entries " + r.getClasspathURIs().size());
        }
        try (var r = new ClassGraph().enableClasspath().enableClassInfo().acceptPackages("com.example").scan()) {
            System.out.println("RESULT com.example " + r.getAllClasses().size());
        }
    }
}
