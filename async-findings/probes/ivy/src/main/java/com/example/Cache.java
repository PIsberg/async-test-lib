package com.example;

import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.apache.ivy.Ivy;
import org.apache.ivy.core.module.descriptor.*;
import org.apache.ivy.core.module.id.ModuleRevisionId;
import org.apache.ivy.core.resolve.ResolveOptions;
import org.apache.ivy.core.settings.IvySettings;
import org.apache.ivy.plugins.resolver.FileSystemResolver;

/**
 * A file repository of N modules (ivy.xml + jar). Threads, each with its own Ivy instance over ONE shared cache
 * (as parallel builds do), resolve a module depending on all of them. Every cached jar must equal the published one.
 * {@code -Dthreads=8 -Dmodules=20 -Drounds=5}
 */
public final class Cache {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), n = Integer.getInteger("modules", 20), rounds = Integer.getInteger("rounds", 5);
        var work = Files.createTempDirectory("ivy");
        var repo = work.resolve("repo");
        var want = new HashMap<String, byte[]>();
        for (int i = 0; i < n; i++) {
            var dir = repo.resolve("org/m" + i + "/1.0");
            Files.createDirectories(dir);
            var jar = new byte[3000 + i * 11]; new Random(i).nextBytes(jar);
            Files.write(dir.resolve("m" + i + "-1.0.jar"), jar);
            Files.writeString(dir.resolve("ivy-1.0.xml"), "<ivy-module version=\"2.0\"><info organisation=\"org\" module=\"m" + i + "\" revision=\"1.0\"/><publications><artifact name=\"m" + i + "\" type=\"jar\" ext=\"jar\"/></publications></ivy-module>");
            want.put("m" + i, jar);
        }
        var printed = new java.util.concurrent.atomic.AtomicBoolean(); var ok = new LongAdder(); var wrong = new LongAdder(); var unresolved = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>(); var problems = new ConcurrentHashMap<String, LongAdder>();
        for (int round = 0; round < rounds; round++) {
            var cache = work.resolve("cache" + round);
            var pool = Executors.newFixedThreadPool(threads);
            var start = new CountDownLatch(1); var done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        var settings = new IvySettings();
                        settings.setDefaultCache(cache.toFile());
                        if ("nio".equals(System.getProperty("lock"))) settings.setDefaultLockStrategy(new org.apache.ivy.plugins.lock.NIOFileLockStrategy(false));
                        if ("file".equals(System.getProperty("lock"))) settings.setDefaultLockStrategy(new org.apache.ivy.plugins.lock.CreateFileLockStrategy(false));
                        if (System.getProperty("lock") == null && !printed.getAndSet(true)) System.out.println("default lock strategy: " + settings.getDefaultLockStrategy().getName());
                        var r = new FileSystemResolver();
                        r.setName("fs"); r.setSettings(settings);
                        r.addIvyPattern(repo + "/[organisation]/[module]/[revision]/ivy-[revision].xml");
                        r.addArtifactPattern(repo + "/[organisation]/[module]/[revision]/[artifact]-[revision].[ext]");
                        settings.addResolver(r); settings.setDefaultResolver("fs");
                        var ivy = Ivy.newInstance(settings);
                        ivy.getLoggerEngine().pushLogger(new org.apache.ivy.util.DefaultMessageLogger(org.apache.ivy.util.Message.MSG_ERR));
                        var md = DefaultModuleDescriptor.newDefaultInstance(ModuleRevisionId.newInstance("app", "app", "1.0"));
                        for (int i = 0; i < n; i++) {
                            var dd = new DefaultDependencyDescriptor(md, ModuleRevisionId.newInstance("org", "m" + i, "1.0"), false, false, true);
                            dd.addDependencyConfiguration("default", "default");
                            md.addDependency(dd);
                        }
                        start.await();
                        var res = ivy.resolve(md, new ResolveOptions().setConfs(new String[] {"default"}).setValidate(false));
                        if (res.hasError()) { unresolved.increment(); for (var pm : res.getAllProblemMessages()) { var s = String.valueOf(pm).replaceAll("[0-9a-f]{6,}", "#"); problems.computeIfAbsent(s.length() > 140 ? s.substring(0, 140) : s, x -> new LongAdder()).increment(); } }
                        for (int i = 0; i < n; i++) {
                            final String name = "m" + i + "-1.0.jar";
                            var p = Files.walk(cache).filter(x -> x.getFileName().toString().equals(name)).findFirst();
                            if (p.isPresent() && Arrays.equals(Files.readAllBytes(p.get()), want.get("m" + i))) ok.increment(); else wrong.increment();
                        }
                    } catch (Throwable e) {
                        var m = String.valueOf(e.getMessage()).split("\n")[0];
                        errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (m.length() > 110 ? m.substring(0, 110) : m), x -> new LongAdder()).increment();
                    } finally { done.countDown(); }
                });
            }
            start.countDown(); done.await(120, TimeUnit.SECONDS); pool.shutdownNow();
        }
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " ivy instances x " + n + " modules x " + rounds + " shared caches: cached jars equal " + ok + ", missing or different " + wrong + ", resolves with errors " + unresolved + ", exceptions " + err + ", problem messages " + new TreeMap<>(problems.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e2 -> e2.getValue().sum()))));
        System.exit(0);
    }
}
