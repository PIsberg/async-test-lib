import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.jgroups.JChannel;
import org.jgroups.ObjectMessage;
import org.jgroups.protocols.*;
import org.jgroups.protocols.pbcast.*;
import org.jgroups.stack.Protocol;

/**
 * Agent-free, JUnit-free repro. NAKACK2.num_messages_sent is a plain int incremented with num_messages_sent++
 * by every sending thread (NAKACK2.java:822, jgroups 5.5.8.Final). Compile and run against the jgroups jar only:
 *   javac -cp jgroups-5.5.8.Final.jar SentCounterMain.java && java -cp .:jgroups-5.5.8.Final.jar SentCounterMain
 */
public class SentCounterMain {
    public static void main(String[] args) throws Exception {
        JChannel a = new JChannel(new Protocol[] { new SHARED_LOOPBACK(), new SHARED_LOOPBACK_PING(), new MERGE3(), new FD_ALL3(),
                new VERIFY_SUSPECT(), new NAKACK2(), new UNICAST3(), new STABLE(), new GMS()}).name("A");
        a.connect("plain");
        int threads = 8, each = 5000;
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread th = new Thread(() -> {
                try { go.await(); for (int i = 0; i < each; i++) a.send(new ObjectMessage(null, "x")); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            th.start();
            ts.add(th);
        }
        go.countDown();
        for (Thread th : ts) th.join();
        int stat = ((NAKACK2) a.getProtocolStack().findProtocol(NAKACK2.class)).getNumMessagesSent();
        a.close();
        System.out.println("sent=" + (threads * each) + " stat=" + stat + " lost=" + (threads * each - stat));
    }
}
