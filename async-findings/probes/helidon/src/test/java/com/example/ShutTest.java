package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ShutTest {
  @Test void stopInFlight() throws Exception { String r = Shut.run(24, false); System.out.println("RESULT stop " + r); assertTrue(r.contains("bad=0 ") && r.contains("stopHung=false"), r); }
  @Test void concurrentStops() throws Exception { String r = Shut.run(16, true); System.out.println("RESULT stops " + r); assertTrue(r.contains("bad=0 ") && r.contains("stopHung=false"), r); }
  @Test void restart() throws Exception { String r = Shut.restart(30); System.out.println("RESULT restart " + r); assertTrue(r.contains("hung=0"), r); }
}
