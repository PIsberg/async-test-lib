package com.example;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcInitConfig;
import io.quarkus.arc.processor.BeanArchives;
import io.quarkus.arc.processor.BeanProcessor;
import io.quarkus.arc.processor.ResourceOutput;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import org.jboss.jandex.Indexer;

/** Runs the ArC build-time processor in-process, writes the generated classes next to the test classes, starts the container. */
public final class Boot {
    private Boot() {}

    private static boolean built;

    /** Re-initialises the container after Arc.shutdown(), generating the classes only once. */
    public static synchronized void start0() throws Exception { start(); }

    public static synchronized void start() throws Exception {
        if (built) { if (Arc.container() == null) Arc.initialize(ArcInitConfig.builder().build()); return; }
        built = true;
        Beans.reset();
        Indexer indexer = new Indexer();
        for (Class<?> c : Beans.class.getDeclaredClasses()) {
            try (InputStream in = Beans.class.getClassLoader().getResourceAsStream(c.getName().replace('.', '/') + ".class")) { indexer.index(in); }
        }
        var index = BeanArchives.buildImmutableBeanArchiveIndex(indexer.complete());
        File out = new File(Beans.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        BeanProcessor.builder().setName("probe")
                .setImmutableBeanArchiveIndex(index)
                .setComputingBeanArchiveIndex(BeanArchives.buildComputingBeanArchiveIndex(Boot.class.getClassLoader(), new ConcurrentHashMap<>(), index))
                .setOutput(r -> {
                    switch (r.getType()) {
                        case JAVA_CLASS -> r.writeTo(out);
                        case SERVICE_PROVIDER -> {
                            Path p = out.toPath().resolve("META-INF/services").resolve("io.quarkus.arc.ComponentsProvider");
                            Files.createDirectories(p.getParent()); Files.write(p, r.getData());
                        }
                        default -> throw new IllegalArgumentException();
                    }
                }).build().process();
        Arc.initialize(ArcInitConfig.builder().build());
    }
}
