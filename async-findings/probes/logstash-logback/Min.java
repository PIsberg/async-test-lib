import java.lang.invoke.*;
public class Min {
    static class A { protected long v; }
    static class B extends A { }
    static class C { long w; }
    public static void main(String[] a) throws Throwable {
        var l = MethodHandles.lookup();
        var own = l.findVarHandle(C.class, "w", long.class);
        System.out.println("declared field: " + own.describeConstable().isPresent());
        var inh = l.findVarHandle(B.class, "v", long.class);
        try { System.out.println("inherited field: " + inh.describeConstable().isPresent()); }
        catch (Throwable t) { System.out.println("inherited field: " + t); }
    }
}
