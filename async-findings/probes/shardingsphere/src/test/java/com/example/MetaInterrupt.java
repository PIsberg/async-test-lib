package com.example;
import java.sql.*; import javax.sql.DataSource;
/** The datasource is built by a thread whose interrupt flag is set: MetaDataLoader.load swallows the InterruptedException and returns what it has merged so far. */
public class MetaInterrupt {
  public static void main(String[] a) throws Exception {
    Thread.currentThread().interrupt();
    DataSource ds;
    try { ds=Smoke.make("meta"); } catch(Throwable t){ System.out.println("make threw "+t); return; }
    System.out.println("flag after make="+Thread.interrupted());
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ p.setInt(1,3);p.setString(2,"x");p.executeUpdate(); System.out.println("insert ok"); }
    catch(Throwable t){ System.out.println("insert threw "+t); }
    try(Connection c=ds.getConnection(); ResultSet r=c.createStatement().executeQuery("SELECT count(*) FROM t_order")){r.next();System.out.println("count="+r.getInt(1));}
    catch(Throwable t){ System.out.println("select threw "+t); }
  }
}
