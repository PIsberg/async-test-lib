package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.concurrent.*;
/** Two threads open a connection and statement before any DDL; the DDL then runs strictly one after the other (no overlap in time). */
public class Ddl6 {
  public static void main(String[] a) throws Exception { DataSource ds=Smoke.make("ddl6");
  ExecutorService e1=Executors.newSingleThreadExecutor(), e2=Executors.newSingleThreadExecutor();
  boolean early=!Boolean.getBoolean("late");
  Statement[] st=new Statement[2];
  st[0]=e1.submit(()->ds.getConnection().createStatement()).get();
  st[1]=early?e2.submit(()->ds.getConnection().createStatement()).get():null;
  e1.submit(()->run(st[0],"CREATE TABLE t_a (id INT PRIMARY KEY, v VARCHAR(10))")).get();
  if(st[1]==null) st[1]=e2.submit(()->ds.getConnection().createStatement()).get();
  Statement s1=st[1];
  e2.submit(()->run(s1,"CREATE TABLE t_b (id INT PRIMARY KEY, v VARCHAR(10))")).get();
  System.out.println("a: "+e1.submit(()->ins(ds,"t_a")).get()+"  b: "+e2.submit(()->ins(ds,"t_b")).get());
  System.exit(0);
}
 static String run(Statement s,String sql){ try{ s.execute(sql); return "ok"; } catch(Throwable e){ return "FAILED "+e; } }
 static String ins(DataSource ds,String t){ try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute("INSERT INTO "+t+" VALUES (1,'a')"); return "ok"; } catch(Throwable e){ return "FAILED "+e.getClass().getSimpleName(); } }
}
