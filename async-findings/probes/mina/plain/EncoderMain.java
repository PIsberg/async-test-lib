import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.mina.core.future.ConnectFuture;
import org.apache.mina.core.service.IoHandlerAdapter;
import org.apache.mina.core.session.IoSession;
import org.apache.mina.filter.codec.ProtocolCodecFilter;
import org.apache.mina.filter.codec.textline.TextLineCodecFactory;
import org.apache.mina.transport.socket.nio.NioSocketAcceptor;
import org.apache.mina.transport.socket.nio.NioSocketConnector;

/**
 * Agent-free, JUnit-free repro. TextLineEncoder keeps ONE CharsetEncoder per session in a session attribute
 * (TextLineEncoder.java:149-154, mina-core 2.2.10) and encodes in the thread that calls IoSession.write. N threads
 * writing to one session therefore share a CharsetEncoder, which is not thread-safe. Every line written is distinct and
 * well formed; the server counts what it receives and flags any line that is not one of those written.
 *   javac -cp mina-core.jar:slf4j-api.jar EncoderMain.java && java -cp .:mina-core.jar:slf4j-api.jar:slf4j-nop.jar EncoderMain
 */
public class EncoderMain {
    static final String WIDE = "" + (char) 233 + (char) 232 + (char) 252 + (char) 0x4e2d + (char) 0x6587;

    public static void main(String[] args) throws Exception {
        int threads = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        int each = args.length > 1 ? Integer.parseInt(args[1]) : 5000;
        Set<String> expected = ConcurrentHashMap.newKeySet();
        for (int t = 0; t < threads; t++) for (int i = 0; i < each; i++) expected.add(line(t, i));
        Set<String> seen = ConcurrentHashMap.newKeySet();
        AtomicInteger received = new AtomicInteger(), garbled = new AtomicInteger(), dup = new AtomicInteger();
        NioSocketAcceptor acceptor = new NioSocketAcceptor();
        acceptor.getFilterChain().addLast("codec", new ProtocolCodecFilter(new TextLineCodecFactory(StandardCharsets.UTF_8)));
        acceptor.setHandler(new IoHandlerAdapter() {
            @Override public void messageReceived(IoSession s, Object m) {
                received.incrementAndGet();
                String l = m.toString();
                if (!expected.contains(l)) garbled.incrementAndGet();
                else if (!seen.add(l)) dup.incrementAndGet();
            }
        });
        acceptor.bind(new InetSocketAddress("127.0.0.1", 0));
        NioSocketConnector connector = new NioSocketConnector();
        connector.getFilterChain().addLast("codec", new ProtocolCodecFilter(new TextLineCodecFactory(StandardCharsets.UTF_8)));
        AtomicInteger caught = new AtomicInteger();
        StringBuilder firstCaught = new StringBuilder();
        connector.setHandler(new IoHandlerAdapter() {
            @Override public void exceptionCaught(IoSession s, Throwable cause) {
                if (caught.getAndIncrement() == 0) firstCaught.append(cause);
            }
        });
        ConnectFuture f = connector.connect(new InetSocketAddress("127.0.0.1", acceptor.getLocalAddress().getPort()));
        f.awaitUninterruptibly();
        IoSession client = f.getSession();
        AtomicInteger writeErrors = new AtomicInteger();
        StringBuilder firstError = new StringBuilder();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tt = t;
            Thread th = new Thread(() -> {
                try { go.await(); } catch (InterruptedException e) { return; }
                for (int i = 0; i < each; i++) {
                    try { client.write(line(tt, i)); }
                    catch (Throwable e) { if (writeErrors.getAndIncrement() == 0) firstError.append(e); }
                }
            });
            th.start();
            ts.add(th);
        }
        go.countDown();
        for (Thread th : ts) th.join();
        for (int i = 0; i < 200 && received.get() < threads * each - writeErrors.get(); i++) Thread.sleep(50);
        System.out.println("written=" + (threads * each) + " writeErrors=" + writeErrors + " received=" + received + " distinctExpected=" + seen.size()
                + " garbled=" + garbled + " dup=" + dup + " clientExceptionCaught=" + caught + (firstCaught.length() > 0 ? " first=" + firstCaught : "") + (firstError.length() > 0 ? " firstError=" + firstError : ""));
        client.closeNow().awaitUninterruptibly();
        connector.dispose();
        acceptor.dispose();
    }

    static String line(int t, int i) { return "t" + t + "-i" + i + "-" + WIDE + "-" + "x".repeat(i % 37); }
}
