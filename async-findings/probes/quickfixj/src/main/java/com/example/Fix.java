package com.example;

import java.net.ServerSocket;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import quickfix.*;
import quickfix.field.*;

/** An acceptor and an initiator in one JVM, talking FIX.4.4 over loopback. The store of both sides is the one given. */
public final class Fix implements AutoCloseable {
    public static final int ID = 11; // ClOrdID

    /** Counts the application messages one side receives, by their ClOrdID. */
    public static final class Side extends ApplicationAdapter {
        public final Map<String, Integer> received = new ConcurrentHashMap<>();
        public final LongAdder logons = new LongAdder(), resends = new LongAdder();
        /** MsgSeqNum to ClOrdID of what this side handed to the store, the latest wins. */
        public final Map<Integer, String> numbered = new ConcurrentHashMap<>();

        @Override
        public void fromApp(Message message, SessionID id) throws FieldNotFound {
            received.merge(message.getString(ID), 1, Integer::sum);
        }

        @Override
        public void onLogon(SessionID id) {
            logons.increment();
        }

        @Override
        public void toApp(Message message, SessionID id) {
            if (message.getHeader().isSetField(PossDupFlag.FIELD)) resends.increment();
            else {
                try {
                    numbered.put(message.getHeader().getInt(MsgSeqNum.FIELD), message.getString(ID));
                } catch (FieldNotFound e) {
                    throw new AssertionError(e);
                }
            }
        }
    }

    public final Side server = new Side(), client = new Side();
    public final SessionID serverId, clientId;
    private final SocketAcceptor acceptor;
    private final SocketInitiator initiator;
    public final Queue<String> errors = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger NAMES = new AtomicInteger();

    public Fix(String store) throws Exception {
        int port;
        try (var s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        String n = ProcessHandle.current().pid() + "x" + NAMES.incrementAndGet();
        serverId = new SessionID("FIX.4.4", "SERVER" + n, "CLIENT" + n);
        clientId = new SessionID("FIX.4.4", "CLIENT" + n, "SERVER" + n);
        Path dir = Files.createDirectories(Path.of("target", "stores", n));
        var a = settings(serverId, "acceptor", dir.resolve("server"), port);
        var i = settings(clientId, "initiator", dir.resolve("client"), port);
        LogFactory log = id -> new Log() {
            public void clear() {
            }

            public void onIncoming(String m) {
            }

            public void onOutgoing(String m) {
            }

            public void onEvent(String m) {
            }

            public void onErrorEvent(String m) {
                if (errors.size() < 20000) errors.add(id.getSenderCompID().substring(0, 6) + " " + m);
            }
        };
        acceptor = new SocketAcceptor(server, factory(store, a), a, log, new DefaultMessageFactory());
        initiator = new SocketInitiator(client, factory(store, i), i, log, new DefaultMessageFactory());
        acceptor.start();
        initiator.start();
        awaitLogon(20);
    }

    private static MessageStoreFactory factory(String store, SessionSettings s) {
        return switch (store) {
            case "memory" -> new MemoryStoreFactory();
            case "file" -> new FileStoreFactory(s);
            case "cachedfile" -> new CachedFileStoreFactory(s);
            default -> throw new IllegalArgumentException(store);
        };
    }

    private static SessionSettings settings(SessionID id, String type, Path dir, int port) {
        var s = new SessionSettings();
        s.setString(id, "ConnectionType", type);
        s.setString(id, "NonStopSession", "Y");
        s.setString(id, "HeartBtInt", "30");
        s.setString(id, "UseDataDictionary", "N");
        s.setString(id, "FileStorePath", dir.toString());
        s.setString(id, "ReconnectInterval", "1");
        if (Boolean.getBoolean("reset")) s.setString(id, "ResetOnDisconnect", "Y");
        if (type.equals("acceptor")) {
            s.setString(id, "SocketAcceptAddress", "127.0.0.1");
            s.setString(id, "SocketAcceptPort", "" + port);
        } else {
            s.setString(id, "SocketConnectHost", "127.0.0.1");
            s.setString(id, "SocketConnectPort", "" + port);
        }
        return s;
    }

    public Session session(SessionID id) {
        return Session.lookupSession(id);
    }

    public boolean loggedOn() {
        return session(clientId).isLoggedOn() && session(serverId).isLoggedOn();
    }

    public void awaitLogon(int seconds) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!loggedOn()) {
            if (System.nanoTime() > end) throw new AssertionError("no logon within " + seconds + " s " + errors.stream().limit(5).toList());
            Thread.sleep(5);
        }
    }

    public static Message order(String id) {
        var m = new Message();
        m.getHeader().setString(MsgType.FIELD, "D");
        m.setString(ID, id);
        m.setString(55, "ABC");
        return m;
    }

    /** Waits until the receiver has every id, or has not gained one for {@code quiet} seconds. */
    public static Set<String> missing(Set<String> sent, Side receiver, int quiet) throws InterruptedException {
        int last = -1;
        long since = System.nanoTime();
        while (true) {
            var gone = new TreeSet<String>();
            for (String s : sent) if (!receiver.received.containsKey(s)) gone.add(s);
            if (gone.isEmpty()) return gone;
            if (receiver.received.size() != last) {
                last = receiver.received.size();
                since = System.nanoTime();
            } else if (System.nanoTime() - since > TimeUnit.SECONDS.toNanos(quiet)) return gone;
            Thread.sleep(100);
        }
    }

    @Override
    public void close() {
        initiator.stop(true);
        acceptor.stop(true);
    }
}
