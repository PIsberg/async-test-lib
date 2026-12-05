package com.example;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.cojen.tupl.*;

/**
 * Accounts in one index: the first 8 bytes of a value are the balance, the rest is filler of a changing length, so
 * that nodes split and merge and some values are fragmented. A transfer moves 1 between two accounts in one transaction,
 * and inserts or removes a filler record next to them.
 */
public final class Accounts {
    static final int ACCOUNTS = Integer.getInteger("accounts", 300);
    static final long START = 1000;
    static final int BIG = Integer.getInteger("big", 40_000);
    /** Percentage of values drawn from 0..BIG instead of the two small ranges. */
    static final int FRAGMENTED = Integer.getInteger("frag", 3);

    static DatabaseConfig config(File base, DurabilityMode mode) {
        var config = new DatabaseConfig().baseFile(base).createFilePath(true).durabilityMode(mode)
                .minCacheSize(Long.getLong("cache", 8L << 20)).lockTimeout(200, TimeUnit.MILLISECONDS);
        // -Dauto=false turns the automatic checkpoints off
        if (!Boolean.parseBoolean(System.getProperty("auto", "true"))) config.checkpointRate(-1, TimeUnit.SECONDS);
        return config;
    }

    static byte[] key(int account) {
        return String.format("account-%06d", account).getBytes();
    }

    static byte[] value(long balance) {
        var r = ThreadLocalRandom.current();
        int kind = r.nextInt(100);
        int filler = kind >= 100 - FRAGMENTED ? r.nextInt(BIG) : kind < 60 ? r.nextInt(40) : r.nextInt(1500);
        var b = ByteBuffer.allocate(12 + filler);
        b.putLong(balance).putInt(filler);
        for (int i = 0; i < filler; i++) b.put((byte) filler);
        return b.array();
    }

    /** The balance, after checking that the filler is whole. */
    static long balance(byte[] value) {
        var b = ByteBuffer.wrap(value);
        long balance = b.getLong();
        int filler = b.getInt();
        if (value.length != 12 + filler) throw new AssertionError("value of " + value.length + " bytes says filler " + filler);
        for (int i = 12; i < value.length; i++) {
            if (value[i] != (byte) filler) throw new AssertionError("filler of " + filler + " bytes damaged at " + i);
        }
        return balance;
    }

    static void create(Database db) throws IOException {
        Index ix = db.openIndex("accounts");
        for (int i = 0; i < ACCOUNTS; i++) ix.store(null, key(i), value(START));
    }

    static void transfer(Index ix, Transaction txn) throws IOException {
        var r = ThreadLocalRandom.current();
        int from = r.nextInt(ACCOUNTS), to = (from + 1 + r.nextInt(ACCOUNTS - 1)) % ACCOUNTS;
        long a = balance(ix.load(txn, key(from)));
        long b = balance(ix.load(txn, key(to)));
        ix.store(txn, key(from), value(a - 1));
        ix.store(txn, key(to), value(b + 1));
        byte[] filler = (new String(key(from)) + "-filler-" + r.nextInt(8)).getBytes();
        ix.store(txn, filler, r.nextBoolean() ? null : value(0));
    }

    /** {@return the sum of all balances, read under one repeatable read transaction} */
    static long total(Index ix, Transaction txn) throws IOException {
        long total = 0;
        int n = 0;
        try (Cursor c = ix.newCursor(txn)) {
            for (c.first(); c.key() != null; c.next()) {
                long balance = balance(c.value());
                if (!new String(c.key()).contains("-filler-")) {
                    total += balance;
                    n++;
                }
            }
        }
        if (n != ACCOUNTS) throw new AssertionError("scan saw " + n + " accounts of " + ACCOUNTS);
        return total;
    }

    static String check(Database db) throws IOException {
        Index ix = db.openIndex("accounts");
        long total = total(ix, null);
        boolean ok = db.verify(null, 4);
        return "total " + total + " of " + ACCOUNTS * START + ", verify " + ok;
    }
}
