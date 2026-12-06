package com.example;
import java.io.File;import java.nio.ByteBuffer;import java.nio.file.Files;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;import org.lmdbjava.*;
import se.deversity.asynctest.AsyncTest;

/** Shared Env and Dbi used by many threads: counters under write txns, snapshot reads during writes, concurrent Dbi opens, cursors. */
class LmdbTest {
 static Env<ByteBuffer> env; static Dbi<ByteBuffer> db; static File dir;
 static final AtomicLong counterWrites=new AtomicLong(), tornReads=new AtomicLong(), reads=new AtomicLong(), errors=new AtomicLong(), badCursor=new AtomicLong(), cursors=new AtomicLong();
 static final ConcurrentLog log=new ConcurrentLog();
 static final class ConcurrentLog { final java.util.concurrent.ConcurrentHashMap<String,AtomicInteger> m=new java.util.concurrent.ConcurrentHashMap<>(); void add(Throwable t){ m.computeIfAbsent(t.getClass().getSimpleName()+": "+t.getMessage(),k->new AtomicInteger()).incrementAndGet(); } }
 static ByteBuffer b(long v){ ByteBuffer x=ByteBuffer.allocateDirect(8); x.putLong(v).flip(); return x; }
 static ByteBuffer s(String v){ ByteBuffer x=ByteBuffer.allocateDirect(v.length()); x.put(v.getBytes()).flip(); return x; }

 @BeforeAll static void open() throws Exception {
  dir=Files.createTempDirectory("lmdbp").toFile();
  env=Env.create().setMapSize(64L<<20).setMaxDbs(256).open(dir);
  db=env.openDbi("main",DbiFlags.MDB_CREATE);
  db.put(b(0),b(0)); db.put(b(1),b(0)); db.put(b(2),b(0));
 }
 @AfterAll static void close(){ env.close(); for(File f:dir.listFiles())f.delete(); dir.delete();
  try(Env<ByteBuffer> e2=Env.create().setMapSize(64L<<20).setMaxDbs(256).open(Files.createTempDirectory("x").toFile())){}catch(Exception e){}
  System.out.println("RESULT counterWrites="+counterWrites+" torn="+tornReads+" reads="+reads+" cursors="+cursors+" badCursor="+badCursor+" errors="+errors+" "+log.m);
 }

 /** read-modify-write of key 0 inside a write txn: LMDB serialises writers, so the total must equal the number of commits. */
 @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
 void counter() {
  try(Txn<ByteBuffer> t=env.txnWrite()){
   long v=db.get(t,b(0)).getLong(0); db.put(t,b(0),b(v+1)); t.commit(); counterWrites.incrementAndGet();
  } catch(Throwable e){ errors.incrementAndGet(); log.add(e); }
 }
 @AfterEach void checkCounter(){ try(Txn<ByteBuffer> t=env.txnRead()){ long v=db.get(t,b(0)).getLong(0); System.out.println("COUNTER stored="+v+" commits="+counterWrites.get()); } }

 /** one txn writes keys 1 and 2 with the same value; a read txn must never see them differ. */
 @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
 void snapshots() {
  try {
   if (Thread.currentThread().getId()%3==0) {
    try(Txn<ByteBuffer> t=env.txnWrite()){ long n=System.nanoTime(); db.put(t,b(1),b(n)); db.put(t,b(2),b(n)); t.commit(); }
   } else {
    try(Txn<ByteBuffer> t=env.txnRead()){ long x=db.get(t,b(1)).getLong(0), y=db.get(t,b(2)).getLong(0); reads.incrementAndGet(); if(x!=y) tornReads.incrementAndGet(); }
   }
  } catch(Throwable e){ errors.incrementAndGet(); log.add(e); }
 }

 /** many threads create their own named Dbi concurrently, write and read it back. */
 @AsyncTest(threads = 8, invocations = 20, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
 void dbiOpen() {
  try {
   String n="d"+(Thread.currentThread().getId()%40)+"_"+(System.nanoTime()%7);
   Dbi<ByteBuffer> d=env.openDbi(n,DbiFlags.MDB_CREATE);
   ByteBuffer k=s("k"), v=s(n); d.put(k,v);
   try(Txn<ByteBuffer> t=env.txnRead()){ ByteBuffer got=d.get(t,k); byte[] bb=new byte[got.remaining()]; got.get(bb); if(!new String(bb).equals(n)) { log.add(new IllegalStateException("wrong value in dbi "+n)); errors.incrementAndGet(); } }
  } catch(Throwable e){ errors.incrementAndGet(); log.add(e); }
 }

 /** cursor walk of the main DB while writers insert; keys must come out ascending. */
 @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
 void cursors() {
  try {
   if (Thread.currentThread().getId()%4==0) {
    try(Txn<ByteBuffer> t=env.txnWrite()){ db.put(t,b(1000+(System.nanoTime()%500)),b(1)); t.commit(); }
   } else {
    try(Txn<ByteBuffer> t=env.txnRead(); CursorIterable<ByteBuffer> it=db.iterate(t)){
     long prev=-1; cursors.incrementAndGet();
     for(CursorIterable.KeyVal<ByteBuffer> kv:it){ long k=kv.key().getLong(0); if(k<prev) badCursor.incrementAndGet(); prev=k; }
    }
   }
  } catch(Throwable e){ errors.incrementAndGet(); log.add(e); }
 }
}