package com.example;
import java.sql.*; import javax.sql.DataSource;
public class Ddl1 { public static void main(String[] a) throws Exception { DataSource ds=Smoke.make("ddl1");
  try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute("CREATE TABLE t_tmp (id INT PRIMARY KEY, v VARCHAR(10))"); System.out.println("created"); s.execute("INSERT INTO t_tmp VALUES (1,'a')"); System.out.println("inserted"); s.execute("DROP TABLE t_tmp"); System.out.println("dropped"); } catch(Throwable e){ e.printStackTrace(System.out);} } }
