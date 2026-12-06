package com.example;
import java.io.File;import java.nio.ByteBuffer;import java.nio.file.Files;
import org.junit.jupiter.api.Test;import org.lmdbjava.*;
class SmokeTest { @Test void smoke() throws Exception {
 File d=Files.createTempDirectory("lmdb").toFile();
 try(Env<ByteBuffer> env=Env.create().setMapSize(10<<20).setMaxDbs(4).open(d)){
  Dbi<ByteBuffer> db=env.openDbi("a",DbiFlags.MDB_CREATE);
  ByteBuffer k=ByteBuffer.allocateDirect(8),v=ByteBuffer.allocateDirect(8); k.putLong(1).flip(); v.putLong(2).flip();
  db.put(k,v);
  try(Txn<ByteBuffer> t=env.txnRead()){System.out.println("GOT "+db.get(t,k).getLong());}
 }}}