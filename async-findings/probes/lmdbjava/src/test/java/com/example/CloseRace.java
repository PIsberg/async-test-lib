package com.example;
import java.io.File;import java.nio.file.Files;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
import org.lmdbjava.*;
/** Plain Java: N threads call Env.close() on the same Env at once. close() is documented to return silently when already closed. */
public class CloseRace {
 public static void main(String[] a) throws Exception {
  int rounds=Integer.getInteger("rounds",2000), threads=Integer.getInteger("threads",2);
  var ex=Executors.newFixedThreadPool(threads); int doubles=0, thrown=0;
  for(int r=0;r<rounds;r++){
   File d=Files.createTempDirectory("lmdbc").toFile();
   Env<java.nio.ByteBuffer> env=Env.create().setMapSize(1<<20).open(d);
   var gate=new CyclicBarrier(threads); var fs=new java.util.ArrayList<Future<?>>();
   for(int t=0;t<threads;t++) fs.add(ex.submit(()->{gate.await();env.close();return null;}));
   for(var f:fs){try{f.get();}catch(ExecutionException e){thrown++; if(thrown<4)System.out.println("thrown "+e.getCause());}}
   for(var f:d.listFiles())f.delete(); d.delete();
  }
  System.out.println("DONE rounds="+rounds+" threads="+threads+" thrown="+thrown); ex.shutdown();
 }}