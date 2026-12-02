package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.ArchiveInputStream;
import org.apache.commons.compress.archivers.ArchiveOutputStream;
import org.apache.commons.compress.archivers.ArchiveStreamFactory;
import org.apache.commons.compress.compressors.CompressorInputStream;
import org.apache.commons.compress.compressors.CompressorOutputStream;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/** Shared stream factories and the libraries' static tables (CRC, Huffman, BZip2): per-body round trips must return the input. */
class CompressProbeTest {
    static final ArchiveStreamFactory AF = ArchiveStreamFactory.DEFAULT;
    static final CompressorStreamFactory CF = CompressorStreamFactory.getSingleton();
    static final String[] COMPRESSORS = {CompressorStreamFactory.GZIP, CompressorStreamFactory.BZIP2, CompressorStreamFactory.XZ, CompressorStreamFactory.DEFLATE, CompressorStreamFactory.LZ4_FRAMED, CompressorStreamFactory.SNAPPY_FRAMED};
    static final String[] ARCHIVERS = {ArchiveStreamFactory.ZIP, ArchiveStreamFactory.TAR, ArchiveStreamFactory.JAR, ArchiveStreamFactory.CPIO, ArchiveStreamFactory.AR};
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a stream threw");
        assertEquals(0, wrong.get(), "a round trip returned different bytes");
    }

    static byte[] data(int n) {
        byte[] b = new byte[3000 + n % 500];
        for (int i = 0; i < b.length; i++) b[i] = (byte) ((i * 31 + n) % (i % 7 == 0 ? 251 : 13));
        return b;
    }

    @AsyncTest(threads = 6, invocations = 20, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            byte[] in = data(n);
            String c = COMPRESSORS[n % COMPRESSORS.length];
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (CompressorOutputStream o = CF.createCompressorOutputStream(c, bo)) { o.write(in); }
            byte[] back;
            try (CompressorInputStream i = CF.createCompressorInputStream(c, new ByteArrayInputStream(bo.toByteArray()))) { back = i.readAllBytes(); }
            if (!Arrays.equals(in, back)) wrong.incrementAndGet();
            String a = ARCHIVERS[n % ARCHIVERS.length];
            ByteArrayOutputStream ao = new ByteArrayOutputStream();
            try (ArchiveOutputStream<ArchiveEntry> o = AF.createArchiveOutputStream(a, ao)) {
                ArchiveEntry e = switch (a) {
                    case ArchiveStreamFactory.ZIP, ArchiveStreamFactory.JAR -> new org.apache.commons.compress.archivers.zip.ZipArchiveEntry("f" + n);
                    case ArchiveStreamFactory.TAR -> new org.apache.commons.compress.archivers.tar.TarArchiveEntry("f" + n);
                    case ArchiveStreamFactory.CPIO -> new org.apache.commons.compress.archivers.cpio.CpioArchiveEntry("f" + n);
                    default -> new org.apache.commons.compress.archivers.ar.ArArchiveEntry("f" + n, in.length);
                };
                if (e instanceof org.apache.commons.compress.archivers.zip.ZipArchiveEntry z) z.setSize(in.length);
                if (e instanceof org.apache.commons.compress.archivers.tar.TarArchiveEntry t) t.setSize(in.length);
                if (e instanceof org.apache.commons.compress.archivers.cpio.CpioArchiveEntry p) { p.setSize(in.length); p.setMode(0100644); }
                o.putArchiveEntry(e);
                o.write(in);
                o.closeArchiveEntry();
                o.finish();
            }
            try (ArchiveInputStream<?> i = AF.createArchiveInputStream(new java.io.BufferedInputStream(new ByteArrayInputStream(ao.toByteArray())))) {
                ArchiveEntry e = i.getNextEntry();
                if (e == null || !Arrays.equals(in, i.readAllBytes())) wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
