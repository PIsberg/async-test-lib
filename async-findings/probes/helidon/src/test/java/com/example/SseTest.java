package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class SseTest {
  @Test void sse() throws Exception { try (Srv s = new Srv()) { String r = Sse.run(s.client(), 16, 60); System.out.println("RESULT sse " + r); assertTrue(r.contains("bad=0 err=0"), r); } }
}
