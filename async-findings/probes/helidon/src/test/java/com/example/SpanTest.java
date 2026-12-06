package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class SpanTest {
  @Test void spans() throws Exception {
    StringBuilder bad = new StringBuilder();
    try (Srv s = new Srv()) {
      for (String sc : new String[]{"normal", "status404", "post", "closedUnread", "streamPartial", "readTimeout", "interrupt"}) {
        String r = Span.scenario(sc, s.base(), 20); System.out.println("RESULT span " + r); if (!r.endsWith("NEVER-ENDED=0")) bad.append(r).append('\n'); }
    }
    String r = Span.refused(10); System.out.println("RESULT span " + r); if (!r.endsWith("NEVER-ENDED=0")) bad.append(r).append('\n');
    assertEquals("", bad.toString());
  }
}
