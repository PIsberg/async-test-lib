package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CfgTest {
  @Test void reload() throws Exception { String r = Cfg.reload(8, 150); System.out.println("RESULT cfg " + r); assertTrue(r.contains("torn=0 errs=0") && r.contains("eventsBackwards=0"), r); assertTrue(r.contains("final=150"), r); }
}
