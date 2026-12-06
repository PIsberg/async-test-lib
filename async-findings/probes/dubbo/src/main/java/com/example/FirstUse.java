package com.example;
import java.util.*;
import java.util.concurrent.*;
import org.apache.dubbo.config.*;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

/** Many threads call get() on one fresh ReferenceConfig at once: how many distinct proxies, how many refer() calls. */
public class FirstUse {
    public static void main(String[] a) throws Exception {
        int T = Integer.getInteger("threads", 16), rounds = Integer.getInteger("rounds", 5);
        int port = Env.PORT;
        ServiceConfig<Svc> service = new ServiceConfig<>();
        service.setInterface(Svc.class); service.setRef(new SvcImpl());
        DubboBootstrap boot = DubboBootstrap.newInstance();
        boot.application(new ApplicationConfig("probe")).protocol(new ProtocolConfig("dubbo", port))
            .registry(new RegistryConfig("N/A")).service(service).start();
        ExecutorService ex = Executors.newFixedThreadPool(T);
        for (int r = 0; r < rounds; r++) {
            ReferenceConfig<Svc> ref = new ReferenceConfig<>();
            ref.setInterface(Svc.class);
            ref.setUrl("dubbo://127.0.0.1:" + port + "/" + Svc.class.getName());
            ref.setTimeout(10000); ref.setCheck(false);
            boot.reference(ref);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Svc>> fs = new ArrayList<>();
            for (int t = 0; t < T; t++) fs.add(ex.submit(() -> { go.await(); return ref.get(); }));
            go.countDown();
            Set<Svc> proxies = Collections.newSetFromMap(new IdentityHashMap<>());
            int errs = 0;
            for (Future<Svc> f : fs) { try { proxies.add(f.get(60, TimeUnit.SECONDS)); } catch (Exception e) { errs++; } }
            System.out.println("RESULT round " + r + " distinct proxies=" + proxies.size() + " errors=" + errs
                + " works=" + (proxies.iterator().hasNext() && "ok:x".equals(proxies.iterator().next().echo("x"))));
        }
        boot.stop(); System.exit(0);
    }
}
