package com.example;
import java.util.concurrent.CompletableFuture;
import org.apache.dubbo.rpc.RpcContext;
public class SvcImpl implements Svc {
    public String echo(String s) { return "ok:" + s; }
    public int add(int a, int b) { return a + b; }
    public String att(String key) { return RpcContext.getServerAttachment().getAttachment(key); }
    public CompletableFuture<String> asyncEcho(String s) {
        return CompletableFuture.supplyAsync(() -> "async:" + s);
    }
    public String slow(String s, long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return "slow:" + s;
    }
}
