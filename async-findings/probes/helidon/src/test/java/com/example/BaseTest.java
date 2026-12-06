package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class BaseTest {
  @Test void echoShared() throws Exception { try (Srv s = new Srv()) { String r = Plain.echo(s.client(), 16, 400); System.out.println("RESULT echo " + r); assertTrue(r.contains("wrong=0 err=0"), r); } }
  @Test void postShared() throws Exception { try (Srv s = new Srv()) { String r = Plain.post(s.client(), 16, 150); System.out.println("RESULT post " + r); assertTrue(r.contains("wrong=0 err=0"), r); } }
}
