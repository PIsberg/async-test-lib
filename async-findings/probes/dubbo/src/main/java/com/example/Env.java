package com.example;
import org.apache.dubbo.config.*;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
public class Env {
    public static final int PORT = Integer.getInteger("dubbo.port", 20891);
    public String query = "";
    public DubboBootstrap boot;
    public ServiceConfig<Svc> service;
    public ReferenceConfig<Svc> ref;
    public Svc start() {
        service = new ServiceConfig<>();
        service.setInterface(Svc.class);
        service.setRef(new SvcImpl());
        ref = new ReferenceConfig<>();
        ref.setInterface(Svc.class);
        ref.setUrl("dubbo://127.0.0.1:" + PORT + "/" + Svc.class.getName() + query);
        ref.setTimeout(10000);
        ref.setCheck(false);
        boot = DubboBootstrap.newInstance();
        boot.application(new ApplicationConfig("probe"))
            .protocol(new ProtocolConfig("dubbo", PORT))
            .registry(new RegistryConfig("N/A"))
            .service(service).reference(ref).start();
        return ref.get();
    }
    public void stop() { boot.stop(); }
    public static void main(String[] a) throws Exception {
        Env e = new Env(); Svc s = e.start();
        System.out.println(s.echo("hi") + " " + s.add(2, 3));
        e.stop();
    }
}
