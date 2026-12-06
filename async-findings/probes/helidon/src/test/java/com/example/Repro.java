package com.example;
/** Agent-free repros, one per confirmed defect. Usage: Repro config | context | span. */
public final class Repro {
  public static void main(String[] a) throws Exception {
    switch (a.length == 0 ? "" : a[0]) {
      case "config" -> { for (int i = 0; i < 5; i++) System.out.println("config " + Lst.register(16, 200)); System.out.println("config " + Lst.registerWhileFiring(400)); }
      case "context" -> System.out.println("context supplier that registers into its own context completed in 5 s: " + Ctx.supplierRegistersSibling(5000)
          + "; register() waited " + Ctx.registerBlockedBySupplier() + " ms behind a 1000 ms supplier");
      case "span" -> { try (Srv s = new Srv()) { for (String sc : new String[]{"normal", "readTimeout", "interrupt"}) System.out.println("span " + Span.scenario(sc, s.base(), 20)); }
        System.out.println("span " + Span.refused(10)); }
      default -> System.out.println("usage: Repro config|context|span");
    }
    System.exit(0);
  }
}
