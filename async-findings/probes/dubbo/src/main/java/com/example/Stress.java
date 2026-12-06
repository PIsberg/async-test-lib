package com.example;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.dubbo.common.extension.ExtensionLoader;
import org.apache.dubbo.rpc.*;

/** Agent-free stress: results, attachments, async, first use identity, shutdown under load. */
public class Stress {
    static int T = Integer.getInteger("threads", 16), N = Integer.getInteger("per", 500);

    static long run(String name, Env e, Svc s, Callable<String> unused) { return 0; }

    public static void main(String[] a) throws Exception {
        Env e = new Env(); Svc s = e.start();
        AtomicInteger bad = new AtomicInteger(), ok = new AtomicInteger();
        ExecutorService ex = Executors.newFixedThreadPool(T);
        // 1 echo/add with unique args
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < T; t++) { final int tt = t; fs.add(ex.submit(() -> {
            for (int i = 0; i < N; i++) {
                String k = tt + "-" + i;
                if (!("ok:" + k).equals(s.echo(k)) || s.add(tt, i) != tt + i) bad.incrementAndGet(); else ok.incrementAndGet();
            } })); }
        for (Future<?> f : fs) f.get();
        System.out.println("echo/add ok=" + ok + " bad=" + bad);
        // 2 attachments
        bad.set(0); ok.set(0); fs.clear();
        for (int t = 0; t < T; t++) { final int tt = t; fs.add(ex.submit(() -> {
            for (int i = 0; i < N; i++) {
                String k = tt + "-" + i;
                RpcContext.getClientAttachment().setAttachment("k", k);
                String r = s.att("k");
                if (!k.equals(r)) bad.incrementAndGet(); else ok.incrementAndGet();
            } })); }
        for (Future<?> f : fs) f.get();
        System.out.println("attachments ok=" + ok + " bad=" + bad);
        // 3 async CF
        bad.set(0); ok.set(0); fs.clear();
        for (int t = 0; t < T; t++) { final int tt = t; fs.add(ex.submit(() -> {
            for (int i = 0; i < N; i++) {
                String k = tt + "-" + i;
                try { String r = s.asyncEcho(k).get(10, TimeUnit.SECONDS);
                    if (!("async:" + k).equals(r)) bad.incrementAndGet(); else ok.incrementAndGet();
                } catch (Exception x) { bad.incrementAndGet(); }
            } return null; })); }
        for (Future<?> f : fs) f.get();
        System.out.println("asyncCF ok=" + ok + " bad=" + bad);
        // 4 extension loader identity
        Set<Object> ids = ConcurrentHashMap.newKeySet();
        CountDownLatch go = new CountDownLatch(1); fs.clear();
        for (int t = 0; t < T; t++) fs.add(ex.submit(() -> { go.await();
            ids.add(ExtensionLoader.getExtensionLoader(org.apache.dubbo.rpc.cluster.LoadBalance.class).getExtension("random"));
            ids.add(ExtensionLoader.getExtensionLoader(org.apache.dubbo.rpc.cluster.LoadBalance.class).getAdaptiveExtension().getClass());
            return null; }));
        go.countDown(); for (Future<?> f : fs) f.get();
        System.out.println("extension identities (expect 2) = " + ids.size());
        // 5 shutdown under load
        AtomicInteger started = new AtomicInteger(), fail = new AtomicInteger(), okk = new AtomicInteger(), weird = new AtomicInteger();
        fs.clear();
        for (int t = 0; t < T; t++) { final int tt = t; fs.add(ex.submit(() -> {
            for (int i = 0; i < 100000; i++) {
                started.incrementAndGet();
                try { String k = tt + "-" + i; String r = s.echo(k);
                    if (!("ok:" + k).equals(r)) weird.incrementAndGet(); else okk.incrementAndGet();
                } catch (Throwable x) { fail.incrementAndGet(); return x.getClass().getSimpleName(); }
            } return null; })); }
        Thread.sleep(500);
        long t0 = System.nanoTime(); e.stop();
        System.out.println("stop took ms " + (System.nanoTime() - t0) / 1_000_000);
        Set<Object> kinds = new TreeSet<>();
        for (Future<?> f : fs) { try { kinds.add(String.valueOf(f.get(30, TimeUnit.SECONDS))); } catch (TimeoutException x) { kinds.add("HANG"); } }
        System.out.println("shutdown: ok=" + okk + " weird=" + weird + " failures=" + fail + " kinds=" + kinds);
        ex.shutdownNow();
        System.exit(0);
    }
}
