package com.example.regressions.arc;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcInitConfig;
import io.quarkus.arc.processor.BeanArchives;
import io.quarkus.arc.processor.BeanProcessor;
import org.jboss.jandex.IndexView;
import org.jboss.jandex.Indexer;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs ArC standalone, as ArC's own {@code ArcTestContainer} does and as the report's probe did: the
 * build-time {@code BeanProcessor} indexes {@link Beans}, writes the generated classes and the
 * {@code ComponentsProvider} service file into target/test-classes, and {@code Arc.initialize} starts the
 * container from them. ArC itself has no telemetry or update check; nothing here leaves the JVM.
 */
final class Boot {

    private static boolean built;

    private Boot() { /* static helpers */ }

    /** Starts the container if none is running, generating the classes on the first call only. */
    static synchronized void start() throws Exception {
        if (!built) {
            generate();
            built = true;
        }
        if (Arc.container() == null) {
            Arc.initialize(ArcInitConfig.builder().build());
        }
    }

    private static void generate() throws Exception {
        Indexer indexer = new Indexer();
        for (Class<?> c : Beans.class.getDeclaredClasses()) {
            try (InputStream in = Beans.class.getClassLoader()
                    .getResourceAsStream(c.getName().replace('.', '/') + ".class")) {
                indexer.index(in);
            }
        }
        IndexView index = BeanArchives.buildImmutableBeanArchiveIndex(indexer.complete());
        File out = new File(Beans.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        BeanProcessor.builder().setName("regression")
                .setImmutableBeanArchiveIndex(index)
                .setComputingBeanArchiveIndex(BeanArchives.buildComputingBeanArchiveIndex(
                        Boot.class.getClassLoader(), new ConcurrentHashMap<>(), index))
                .setOutput(resource -> {
                    switch (resource.getType()) {
                        case JAVA_CLASS -> resource.writeTo(out);
                        case SERVICE_PROVIDER -> {
                            Path p = out.toPath().resolve("META-INF/services").resolve("io.quarkus.arc.ComponentsProvider");
                            Files.createDirectories(p.getParent());
                            Files.write(p, resource.getData());
                        }
                        default -> throw new IllegalArgumentException("unexpected ArC output " + resource.getType());
                    }
                })
                .build().process();
    }
}
