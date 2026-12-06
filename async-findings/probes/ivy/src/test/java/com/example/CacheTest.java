package com.example;

import java.nio.file.*;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ivy.Ivy;
import org.apache.ivy.core.module.descriptor.DefaultDependencyDescriptor;
import org.apache.ivy.core.module.descriptor.DefaultModuleDescriptor;
import org.apache.ivy.core.module.id.ModuleRevisionId;
import org.apache.ivy.core.resolve.ResolveOptions;
import org.apache.ivy.core.settings.IvySettings;
import org.apache.ivy.plugins.resolver.FileSystemResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** Eight workers each resolve 10 modules through their own Ivy over one shared cache per round. No assertion; failed resolves counted. */
class CacheTest {
    static Path repo;
    static volatile Path cache;
    static final AtomicLong resolves = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void publish() throws Exception {
        repo = Files.createTempDirectory("ivyr");
        for (int i = 0; i < 10; i++) {
            var dir = repo.resolve("org/m" + i + "/1.0");
            Files.createDirectories(dir);
            var jar = new byte[3000]; new Random(i).nextBytes(jar);
            Files.write(dir.resolve("m" + i + "-1.0.jar"), jar);
            Files.writeString(dir.resolve("ivy-1.0.xml"), "<ivy-module version=\"2.0\"><info organisation=\"org\" module=\"m" + i + "\" revision=\"1.0\"/><publications><artifact name=\"m" + i + "\" type=\"jar\" ext=\"jar\"/></publications></ivy-module>");
        }
    }

    @BeforeEachInvocation
    void fresh() throws Exception { cache = Files.createTempDirectory("ivyc"); }

    @AsyncTest(threads = 8, invocations = 80, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void resolve() throws Exception {
        var settings = new IvySettings();
        settings.setDefaultCache(cache.toFile());
        var r = new FileSystemResolver();
        r.setName("fs"); r.setSettings(settings);
        r.addIvyPattern(repo + "/[organisation]/[module]/[revision]/ivy-[revision].xml");
        r.addArtifactPattern(repo + "/[organisation]/[module]/[revision]/[artifact]-[revision].[ext]");
        settings.addResolver(r); settings.setDefaultResolver("fs");
        var ivy = Ivy.newInstance(settings);
        ivy.getLoggerEngine().pushLogger(new org.apache.ivy.util.DefaultMessageLogger(org.apache.ivy.util.Message.MSG_ERR));
        var md = DefaultModuleDescriptor.newDefaultInstance(ModuleRevisionId.newInstance("app", "app", "1.0"));
        for (int i = 0; i < 10; i++) {
            var dd = new DefaultDependencyDescriptor(md, ModuleRevisionId.newInstance("org", "m" + i, "1.0"), false, false, true);
            dd.addDependencyConfiguration("default", "default");
            md.addDependency(dd);
        }
        var res = ivy.resolve(md, new ResolveOptions().setConfs(new String[] {"default"}).setValidate(false));
        resolves.incrementAndGet();
        if (res.hasError()) failed.incrementAndGet();
    }

    @AfterAll
    static void report() { System.out.println("RESULT resolves=" + resolves + " with errors=" + failed); }
}
