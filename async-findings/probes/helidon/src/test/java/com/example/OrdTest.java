package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class OrdTest {
  @Test void order() throws Exception { int stale = 0; for (int i = 0; i < 8; i++) { String r = Ord.run(100, i % 2 == 0 ? 0 : 4); System.out.println("RESULT order work=" + (i % 2 == 0 ? 0 : 4) + "ms " + r); if (r.endsWith("STALE")) stale++; } assertEquals(0, stale, "runs where the listener ended on a stale value"); }
}
