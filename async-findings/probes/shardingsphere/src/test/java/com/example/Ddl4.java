package com.example;
import java.sql.*; import javax.sql.DataSource;
/** One thread, two connections opened before any DDL: the second connection's CREATE TABLE removes the first one's table from the metadata. */
public class Ddl4 { public static void main(String[] a) throws Exception { DataSource ds=Smoke.make("ddl4");
  boolean early=!Boolean.getBoolean("lateOpen");
  Connection c1=ds.getConnection(); Connection c2=early?ds.getConnection():null; Statement s1=c1.createStatement(); Statement s2=early?c2.createStatement():null;
  s1.execute("CREATE TABLE t_a (id INT PRIMARY KEY, v VARCHAR(10))");
  if(c2==null) c2=ds.getConnection();
  if(s2==null) s2=c2.createStatement();
  s2.execute("CREATE TABLE t_b (id INT PRIMARY KEY, v VARCHAR(10))");
  for(String n:new String[]{"t_a","t_b"}) try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute("INSERT INTO "+n+" VALUES (1,'a')"); System.out.println("insert ok "+n); } catch(Throwable e){ System.out.println("insert "+n+" FAILED "+e.getClass().getSimpleName()+": "+e.getMessage()); }
  c1.close(); c2.close(); System.exit(0);
} }
