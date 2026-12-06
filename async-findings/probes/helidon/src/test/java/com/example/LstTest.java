package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class LstTest {
  @Test void registerOneThread() throws Exception { String r = Lst.register(1, 3200); System.out.println("RESULT register-1-thread " + r); assertTrue(r.endsWith("lost=0"), r); }
  @Test void register() throws Exception { int bad = 0; for (int i = 0; i < 5; i++) { String r = Lst.register(16, 200); System.out.println("RESULT register-16-threads " + r); if (!r.endsWith("lost=0")) bad++; } assertEquals(0, bad, "runs that lost listeners"); }
  @Test void registerWhileFiring() throws Exception { String r = Lst.registerWhileFiring(400); System.out.println("RESULT while-firing " + r); assertTrue(r.contains("uncaughtOnConfigThreads=0"), r); }
}
