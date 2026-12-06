package com.example;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * One half-open drop: how long until the resumed session carries data again? Nothing releases the server's old socket.
 * -Dkeepalive=20000 -Dlifetime=90000 -Dsession=120 -Dwatch=130; -Dfull=true cuts both sides instead.
 */
public final class Stall {
    public static void main(String[] args) throws Exception {
        boolean full = Boolean.getBoolean("full");
        if (!full) System.setProperty("half", "true");
        int watch = Integer.getInteger("watch", 130);
        try (var echo = new Echo()) {
            var items = new AtomicInteger();
            var last = new AtomicLong(System.nanoTime());
            var error = new AtomicReference<String>();
            echo.client.requestStream(DefaultPayload.create("1000000")).map(Echo::text).subscribe(t -> {
                items.incrementAndGet();
                last.set(System.nanoTime());
            }, e -> error.set(e.toString()));
            Thread.sleep(1000);
            int before = items.get();
            long dropped = System.nanoTime();
            if (full) echo.proxy.cut();
            else echo.half.abandon();
            Thread.sleep(300);
            int atDrop = items.get();
            while (items.get() < atDrop + 100 && error.get() == null && !echo.client.isDisposed() && System.nanoTime() - dropped < TimeUnit.SECONDS.toNanos(watch)) Thread.sleep(50);
            long after = (System.nanoTime() - dropped) / 1_000_000;
            System.out.println("RESULT " + (full ? "full cut" : "half-open drop") + " keepalive=" + Integer.getInteger("keepalive", 20_000) + " lifetime="
                    + Integer.getInteger("lifetime", 90_000) + " ms session=" + Integer.getInteger("session", 120) + " s: "
                    + (items.get() >= atDrop + 100 ? "data again after " + after + " ms" : "no data, gave up watching after " + after + " ms")
                    + ", items before=" + before + " now=" + items + " stream error=" + error.get() + " client disposed=" + echo.client.isDisposed());
        }
        System.exit(0);
    }
}
