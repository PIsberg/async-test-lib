package com.example;
import java.sql.*; import javax.sql.DataSource;
/** Single thread: create two single tables, then use the first. */
public class Ddl2 { public static void main(String[] a) throws Exception { DataSource ds=Smoke.make("ddl2");
  String[] names={"t_a","t_b","t_c"};
  for(String n:names) try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute("CREATE TABLE "+n+" (id INT PRIMARY KEY, v VARCHAR(10))"); System.out.println("created "+n);} catch(Throwable e){ System.out.println("create "+n+" threw "+e);}
  for(String n:names) try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute("INSERT INTO "+n+" VALUES (1,'a')"); System.out.println("insert ok "+n); } catch(Throwable e){ System.out.println("insert "+n+" threw "+e.getClass().getSimpleName()+" "+e.getMessage()); }
  System.exit(0);
} }
