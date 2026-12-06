package com.example;
import java.io.File;import java.nio.ByteBuffer;import java.nio.file.Files;import java.util.concurrent.atomic.*;
import org.lmdbjava.*;
/** Plain Java: readers loop txnRead/get while one thread grows the map with Env.setMapSize. LMDB C docs: no transaction may be active in the process. */
public class ResizeRace {
 public static void main(String[] a) throws Exception {
  File d=Files.createTempDirectory("lmdbr").toFile();
  Env<ByteBuffer> env=Env.create().setMapSize(8L<<20).setMaxDbs(2).open(d);
  Dbi<ByteBuffer> db=env.openDbi("m",DbiFlags.MDB_CREATE);
  ByteBuffer k=ByteBuffer.allocateDirect(8); k.putLong(1).flip(); ByteBuffer v=ByteBuffer.allocateDirect(8); v.putLong(7).flip(); db.put(k,v);
  AtomicBoolean stop=new AtomicBoolean(); AtomicLong ok=new AtomicLong(), bad=new AtomicLong(); var errs=new java.util.concurrent.ConcurrentHashMap<String,AtomicInteger>();
  Thread[] rs=new Thread[6];
  for(int i=0;i<rs.length;i++){ rs[i]=new Thread(()->{ ByteBuffer kk=ByteBuffer.allocateDirect(8); kk.putLong(1).flip();
    while(!stop.get()){ try(Txn<ByteBuffer> t=env.txnRead()){ ByteBuffer g=db.get(t,kk); if(g!=null&&g.getLong(0)==7)ok.incrementAndGet(); else bad.incrementAndGet(); }catch(Throwable e){ errs.computeIfAbsent(e.getClass().getSimpleName()+": "+e.getMessage(),x->new AtomicInteger()).incrementAndGet(); } } }); rs[i].start(); }
  long size=8L<<20; long end=System.currentTimeMillis()+Long.getLong("ms",15000);
  int resizes=0;
  while(System.currentTimeMillis()<end){ size+=1<<20; try{ if(!Boolean.getBoolean("noresize")) env.setMapSize(size); resizes++; }catch(Throwable e){ errs.computeIfAbsent("setMapSize "+e.getClass().getSimpleName()+": "+e.getMessage(),x->new AtomicInteger()).incrementAndGet(); } Thread.sleep(2); }
  stop.set(true); for(Thread t:rs)t.join();
  System.out.println("DONE reads ok="+ok+" wrong="+bad+" resizes="+resizes+" errors="+errs);
  env.close();
 }}