package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.concurrent.*;
/** Strictly sequential DDL from two different threads (phases separated by barriers): is the first thread's table still known afterwards? */
public class Ddl5 { 
  public static void main(String[] a) throws Exception { DataSource ds=Smoke.make("ddl5");
  boolean sameThread=Boolean.getBoolean("same");
  ExecutorService e1=Executors.newSingleThreadExecutor(), e2=sameThread?e1:Executors.newSingleThreadExecutor();
  e1.submit(()->ddl(ds,"CREATE TABLE t_a (id INT PRIMARY KEY, v VARCHAR(10))")).get();
  e2.submit(()->ddl(ds,"CREATE TABLE t_b (id INT PRIMARY KEY, v VARCHAR(10))")).get();
  System.out.println("a: "+e1.submit(()->ddl(ds,"INSERT INTO t_a VALUES (1,'a')")).get()+"  b: "+e2.submit(()->ddl(ds,"INSERT INTO t_b VALUES (1,'a')")).get());
  System.exit(0);
}
 static String ddl(DataSource ds,String sql){ try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute(sql); return "ok"; } catch(Throwable e){ return "FAILED "+e.getClass().getSimpleName(); } }
}
