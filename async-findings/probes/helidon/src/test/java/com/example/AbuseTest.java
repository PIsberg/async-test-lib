package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class AbuseTest {
  @Test void interrupted() throws Exception { try (Srv s = new Srv()) { String r = Abuse.interrupted(s.client(), 8, 60); System.out.println("RESULT interrupted " + r); assertTrue(r.contains("wrong=0 err=0"), r); } }
  @Test void timeouts() throws Exception { try (Srv s = new Srv()) { String r = Abuse.timeouts(s.base(), 8, 40); System.out.println("RESULT timeouts " + r); assertTrue(r.contains("wrong=0 err=0"), r); } }
  @Test void abandoned() throws Exception { try (Srv s = new Srv()) { String r = Abuse.abandoned(s.client(), 8, 60); System.out.println("RESULT abandoned " + r); assertTrue(r.contains("wrong=0 err=0"), r); } }
}
