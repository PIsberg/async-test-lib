package com.example;

import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;

/** A second bind of an inproc address fails. Who owns the address afterwards? {@code -Dtransport=tcp} is the control. */
public final class Bind {
    public static void main(String[] args) {
        String address = "tcp".equals(System.getProperty("transport")) ? "tcp://127.0.0.1:25731" : "inproc://service";
        try (var context = new ZContext()) {
            context.setLinger(0);
            ZMQ.Socket first = context.createSocket(SocketType.PULL);
            ZMQ.Socket second = context.createSocket(SocketType.PULL);
            boolean a = bind(first, address);
            boolean b = bind(second, address);
            ZMQ.Socket push = context.createSocket(SocketType.PUSH);
            push.connect(address);
            push.setSendTimeOut(1000);
            first.setReceiveTimeOut(1000);
            second.setReceiveTimeOut(1000);
            boolean sent = push.send("job");
            String atFirst = first.recvStr();
            String atSecond = second.recvStr();
            System.out.println("RESULT " + address + " first bind=" + a + " second bind=" + b + " sent=" + sent
                    + " received by the socket that bound=" + atFirst + " by the socket whose bind failed=" + atSecond);
            context.destroySocket(second);
            ZMQ.Socket late = context.createSocket(SocketType.PUSH);
            late.setSendTimeOut(1000);
            late.setImmediate(true);
            late.connect(address);
            boolean again = late.send("after");
            System.out.println("RESULT after closing the failed socket: new client sent=" + again + " first received=" + first.recvStr());
        }
    }

    static boolean bind(ZMQ.Socket socket, String address) {
        try {
            return socket.bind(address);
        } catch (org.zeromq.ZMQException e) {
            return false;
        }
    }
}
