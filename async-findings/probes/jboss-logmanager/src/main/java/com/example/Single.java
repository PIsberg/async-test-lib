package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.logging.Level;
import java.util.stream.*;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.jboss.logmanager.handlers.SizeRotatingFileHandler;

/** One thread, SizeRotatingFileHandler; -Dn=2000 -Dbackups=100 -Dsize=65536. Prints which indexes are missing. */
public final class Single {
    public static void main(String[] args) throws Exception {
        int n = Integer.getInteger("n", 2000);
        var dir = Files.createTempDirectory("js");
        var h = new SizeRotatingFileHandler(dir.resolve("log.txt").toFile(), false, Long.getLong("size", 65536L), Integer.getInteger("backups", 100));
        h.setFormatter(new PatternFormatter("%s%n"));
        for (int i = 0; i < n; i++) h.publish(new ExtLogRecord(Level.INFO, "M|0|" + i + "|" + "x".repeat(60) + "|E", "x"));
        h.close();
        var seen = new TreeSet<Integer>();
        int files = 0; long bytes = 0;
        try (var s = Files.list(dir)) {
            for (var f : s.collect(Collectors.toList())) { files++; bytes += Files.size(f); for (var l : Files.readAllLines(f)) { if (l.startsWith("M|")) seen.add(Integer.parseInt(l.split("\\|")[2])); } }
        }
        var missing = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) if (!seen.contains(i)) missing.add(i);
        System.out.println("RESULT n=" + n + " backups=" + Integer.getInteger("backups", 100) + " files=" + files + " bytes=" + bytes + " missing=" + missing.size() + " first missing " + (missing.isEmpty() ? "-" : missing.get(0)) + " last " + (missing.isEmpty() ? "-" : missing.get(missing.size() - 1)));
        System.exit(0);
    }
}
