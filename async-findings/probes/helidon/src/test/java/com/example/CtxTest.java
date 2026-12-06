package com.example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CtxTest {
  @Test void supplierRegisters() throws Exception { assertTrue(Ctx.supplierRegistersSibling(5000), "supplier that registers into its own context hangs"); }
  @Test void registerBlocked() throws Exception { System.out.println("RESULT register blocked ms=" + Ctx.registerBlockedBySupplier()); }
  @Test void churn() throws Exception { String r = Ctx.churn(16, 20000); System.out.println("RESULT churn " + r); assertEquals("nulls=0 bad=0", r); }
  @Test void isolation() throws Exception { String r = Ctx.requestIsolation(64, 2000); System.out.println("RESULT isolation " + r); assertTrue(r.endsWith("bad=0"), r); }
}
