package com.example;
import org.apache.geode.cache.*;
public class Single {
  public static void main(String[] a) throws Exception {
    Cache c=Probe.cache();
    try {
      for (RegionShortcut s : new RegionShortcut[]{RegionShortcut.LOCAL, RegionShortcut.LOCAL_PERSISTENT}) {
      if (s==RegionShortcut.LOCAL_PERSISTENT) continue;
      Region<Integer,String> r=c.<Integer,String>createRegionFactory(s).create("r"+s);
      r.put(1,"v");
      System.out.println(s+" remove(1,\"x\") wrong value -> "+r.remove(1,"x")+" present="+r.containsKey(1));
      System.out.println(s+" remove(1,\"v\") first -> "+r.remove(1,"v")+" present="+r.containsKey(1));
      System.out.println(s+" remove(1,\"v\") second (absent) -> "+r.remove(1,"v"));
      System.out.println(s+" remove(2,\"v\") never present -> "+r.remove(2,"v"));
      System.out.println(s+" replace(1,\"v\",\"w\") absent -> "+r.replace(1,"v","w"));
      System.out.println(s+" replace(1,\"w\") absent -> "+r.replace(1,"w"));
      }
    } finally { c.close(); }
  }
}
