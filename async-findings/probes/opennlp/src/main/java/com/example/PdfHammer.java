package com.example;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

/** Agent-free: many threads load, extract and render PDFs that use standard-14 and non-embedded named fonts (FontMapper, FontCache, CMap cache). */
public final class PdfHammer {
  static byte[] make(int n) throws Exception {
    try (PDDocument d = new PDDocument()) {
      PDPage p = new PDPage(); d.addPage(p);
      Standard14Fonts.FontName[] fn = {Standard14Fonts.FontName.HELVETICA, Standard14Fonts.FontName.TIMES_ROMAN, Standard14Fonts.FontName.COURIER, Standard14Fonts.FontName.HELVETICA_BOLD};
      try (PDPageContentStream c = new PDPageContentStream(d, p)) {
        for (int i = 0; i < 4; i++) { c.beginText(); c.setFont(new PDType1Font(fn[i]), 12); c.newLineAtOffset(50, 700 - 40 * i); c.showText("doc" + n + " line" + i + " abc"); c.endText(); }
      }
      ByteArrayOutputStream o = new ByteArrayOutputStream(); d.save(o); return o.toByteArray();
    }
  }
  static String sig(BufferedImage im) { long h = 17; for (int y = 0; y < im.getHeight(); y += 3) for (int x = 0; x < im.getWidth(); x += 3) h = h * 31 + im.getRGB(x, y); return Long.toHexString(h); }
  static String work(byte[] pdf, boolean render) throws Exception {
    try (PDDocument d = Loader.loadPDF(pdf)) {
      String t = new PDFTextStripper().getText(d);
      return t + (render ? sig(new PDFRenderer(d).renderImageWithDPI(0, 40)) : "");
    }
  }
  public static void main(String[] a) throws Exception {
    int threads = Integer.getInteger("threads", 16), iters = Integer.getInteger("iters", 100); boolean render = !Boolean.getBoolean("norender");
    byte[][] pdfs = new byte[6][]; String[] want = new String[6];
    boolean cold = Boolean.getBoolean("cold");
    for (int i = 0; i < 6; i++) pdfs[i] = make(i);
    Map<Integer, Set<String>> seen = new ConcurrentHashMap<>();
    if (!cold) for (int i = 0; i < 6; i++) want[i] = work(pdfs[i], render);
    Map<String, AtomicInteger> bad = new ConcurrentHashMap<>(); Map<String, String> sample = new ConcurrentHashMap<>();
    CyclicBarrier go = new CyclicBarrier(threads); ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { final int tt = t; fs.add(ex.submit(() -> { go.await();
      for (int k = 0; k < iters; k++) { int i = (k + tt) % 6;
        try { String r = work(pdfs[i], render); if (cold) seen.computeIfAbsent(i, x -> ConcurrentHashMap.newKeySet()).add(r); else Hammer.chk(bad, sample, "pdf", r.equals(want[i]), "doc" + i); }
        catch (Throwable e) { bad.computeIfAbsent("EXC " + e.getClass().getSimpleName(), x -> new AtomicInteger()).incrementAndGet(); sample.putIfAbsent("EXC " + e.getClass().getSimpleName(), String.valueOf(e)); } }
      return null; })); }
    for (var f : fs) f.get(); ex.shutdown();
    if (cold) for (int i = 0; i < 6; i++) { String w = work(pdfs[i], render); for (String s : seen.getOrDefault(i, Set.of())) Hammer.chk(bad, sample, "cold-pdf", s.equals(w), "doc" + i); }
    System.out.println("mismatches=" + bad); sample.forEach((k, v) -> System.out.println("  " + k + ": " + v));
  }
}
