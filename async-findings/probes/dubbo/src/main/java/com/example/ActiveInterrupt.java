package com.example;
import java.util.concurrent.atomic.*;
import org.apache.dubbo.config.*;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

/**
 * ActiveLimitFilter (consumer actives=1, counted per method, so both calls use slow()): a caller waiting for a free slot is interrupted after 200 ms.
 * The first call holds the only slot for HOLD ms. Prints how long the waiter stayed blocked, what it
 * got back and whether its interrupt flag survived.
 */
public class ActiveInterrupt {
    public static void main(String[] a) throws Exception {
        long hold = Long.getLong("hold", 3000);
        // build by hand so actives can be set on the reference
        int port = Env.PORT;
        ServiceConfig<Svc> service = new ServiceConfig<>();
        service.setInterface(Svc.class); service.setRef(new SvcImpl());
        ReferenceConfig<Svc> ref = new ReferenceConfig<>();
        ref.setInterface(Svc.class);
        ref.setUrl("dubbo://127.0.0.1:" + port + "/" + Svc.class.getName() + "?actives=1");
        ref.setTimeout(10000); ref.setActives(1); ref.setCheck(false);
        DubboBootstrap boot = DubboBootstrap.newInstance();
        boot.application(new ApplicationConfig("probe")).protocol(new ProtocolConfig("dubbo", port))
            .registry(new RegistryConfig("N/A")).service(service).reference(ref).start();
        Svc s = ref.get();
        s.echo("warm");
        Thread holder = new Thread(() -> s.slow("hold", hold), "holder");
        holder.start();
        Thread.sleep(300);
        AtomicReference<String> outcome = new AtomicReference<>();
        AtomicBoolean flag = new AtomicBoolean();
        AtomicLong took = new AtomicLong();
        Thread waiter = new Thread(() -> {
            long t0 = System.nanoTime();
            try { outcome.set("returned " + s.slow("w", 10)); }
            catch (Throwable t) { outcome.set("threw " + t.getClass().getSimpleName()); }
            took.set((System.nanoTime() - t0) / 1_000_000);
            flag.set(Thread.currentThread().isInterrupted());
        }, "waiter");
        waiter.start();
        Thread.sleep(200);
        waiter.interrupt();
        waiter.join();
        System.out.println("RESULT hold=" + hold + "ms waiter blocked " + took + " ms after interrupt at ~200 ms; " + outcome + "; interrupt flag after=" + flag);
        holder.join();
        boot.stop();
        System.exit(0);
    }
}
