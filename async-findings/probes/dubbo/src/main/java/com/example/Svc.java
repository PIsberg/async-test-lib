package com.example;
import java.util.concurrent.CompletableFuture;
public interface Svc {
    String echo(String s);
    int add(int a, int b);
    String att(String key);
    CompletableFuture<String> asyncEcho(String s);
    String slow(String s, long ms);
}
