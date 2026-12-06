package com.example;

import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.apache.ignite.*;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.configuration.CacheConfiguration;
import org.junit.jupiter.api.*;

/** Known upstream as IGNITE-29241: an interrupted ATOMIC put of a not yet registered Externalizable value calls the failure handler. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExternalizableTest {
    public static class Ext implements Externalizable { int v; public Ext() {} Ext(int v) { this.v = v; } public void writeExternal(ObjectOutput o) throws IOException { o.writeInt(v); } public void readExternal(ObjectInput i) throws IOException { v = i.readInt(); } }
    public static class Ext2 extends Ext { public Ext2() {} Ext2(int v) { super(v); } }
    public static class Ext3 extends Ext { public Ext3() {} Ext3(int v) { super(v); } }
    public static class Ser implements Serializable { int v; Ser(int v) { this.v = v; } private void writeObject(ObjectOutputStream o) throws IOException { o.defaultWriteObject(); } private void readObject(ObjectInputStream i) throws IOException, ClassNotFoundException { i.defaultReadObject(); } }

    Ignite a;
    @BeforeAll void up() { a = Node.start("ea"); }
    @AfterAll void down() { try { a.close(); } catch (Throwable t) {} }

    static String putInterrupted(IgniteCache<Integer,Object> c, Object v, boolean interrupt) throws Exception {
        var res = new AtomicReference<String>(); var t = new Thread(() -> { if (interrupt) Thread.currentThread().interrupt(); try { c.put(1, v); res.set("ok"); } catch (Throwable e) { res.set(e.getClass().getSimpleName()); } });
        t.start(); t.join(30000); return res.get();
    }

    @Test void interruptedPutOfNewExternalizable() throws Exception {
        IgniteCache<Integer,Object> c = a.getOrCreateCache(new CacheConfiguration<Integer,Object>("ext").setAtomicityMode(CacheAtomicityMode.ATOMIC));
        int before = Node.FAILURES.size();
        String r1 = putInterrupted(c, new Ext(1), true);
        int afterFirst = Node.FAILURES.size();
        String r1b = putInterrupted(c, new Ext(1), true);   // class still unregistered: fails again
        int afterRepeat = Node.FAILURES.size();
        // control: register Ext2 first on a thread that is not interrupted, then interrupted put
        String c0 = putInterrupted(c, new Ext2(1), false); String c1 = putInterrupted(c, new Ext2(2), true);
        int afterControl = Node.FAILURES.size();
        // Serializable with writeObject
        String s1 = putInterrupted(c, new Ser(1), true);
        int afterSer = Node.FAILURES.size();
        System.out.println("RESULT ext interruptedFirstPut=" + r1 + " failureHandlerCalls=" + (afterFirst - before) + " repeat=" + r1b + " repeatHandlerCalls=" + (afterRepeat - afterFirst) + " | control(register first) first=" + c0 + " interrupted=" + c1 + " handlerCalls=" + (afterControl - afterRepeat) + " | serializableWriteObject=" + s1 + " handlerCalls=" + (afterSer - afterControl));
        if (!Node.FAILURES.isEmpty()) System.out.println("RESULT ext firstFailure=" + Node.FAILURES.get(0).substring(0, Math.min(300, Node.FAILURES.get(0).length())));
    }
}
