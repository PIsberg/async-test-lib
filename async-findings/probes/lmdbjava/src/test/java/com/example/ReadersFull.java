package com.example;
import java.io.File;import java.nio.ByteBuffer;import java.nio.file.Files;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
import org.lmdbjava.*;
/** Plain Java: 300 threads hold a read txn at once against maxReaders=126; afterwards every reader slot must be reusable. */
public class ReadersFull {
 public static void main(String[] a) throws Exception {
  File d=Files.createTempDirectory("lmdbf").toFile();
  Env<ByteBuffer> env=Env.create().setMapSize(8L<<20).open(d);
  Dbi<ByteBuffer> db=env.openDbi("m",DbiFlags.MDB_CREATE);
  ByteBuffer k=ByteBuffer.allocateDirect(8); k.putLong(1).flip(); db.put(k,k);
  for(int round=0;round<5;round++){
   int n=300; var ready=new CountDownLatch(n); var done=new CountDownLatch(1); var ok=new AtomicInteger(); var full=new AtomicInteger(); var other=new ConcurrentLinkedQueue<String>();
   var ts=new Thread[n];
   for(int i=0;i<n;i++){ ts[i]=new Thread(()->{ try(Txn<ByteBuffer> t=env.txnRead()){ ok.incrementAndGet(); ready.countDown(); done.await(); }catch(Env.ReadersFullException e){full.incrementAndGet(); ready.countDown();}catch(Throwable e){other.add(e.toString()); ready.countDown();} }); ts[i].start(); }
   ready.await(); done.countDown(); for(var t:ts)t.join();
   int after=0; for(int i=0;i<200;i++){ try(Txn<ByteBuffer> t=env.txnRead()){ after++; } catch(Throwable e){ other.add("after "+e); } }
   System.out.println("round "+round+" held="+ok+" readersFull="+full+" other="+other.size()+(other.isEmpty()?"":" "+other.peek())+" sequentialAfter="+after+" numReaders="+env.info().numReaders);
  }
  env.close();
 }}