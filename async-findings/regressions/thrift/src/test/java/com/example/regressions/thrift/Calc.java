package com.example.regressions.thrift;

import org.apache.thrift.TApplicationException;
import org.apache.thrift.TException;
import org.apache.thrift.TProcessor;
import org.apache.thrift.async.AsyncMethodCallback;
import org.apache.thrift.async.TAsyncClient;
import org.apache.thrift.async.TAsyncClientManager;
import org.apache.thrift.async.TAsyncMethodCall;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.protocol.TField;
import org.apache.thrift.protocol.TMessage;
import org.apache.thrift.protocol.TMessageType;
import org.apache.thrift.protocol.TProtocol;
import org.apache.thrift.protocol.TProtocolFactory;
import org.apache.thrift.protocol.TProtocolUtil;
import org.apache.thrift.protocol.TStruct;
import org.apache.thrift.protocol.TType;
import org.apache.thrift.transport.TMemoryInputTransport;
import org.apache.thrift.transport.TNonblockingTransport;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransport;
import org.apache.thrift.transport.layered.TFramedTransport;

import java.net.InetAddress;

/**
 * A calculator service with one method, {@code add(i32 a, i32 b)} returning {@code i32}, written by
 * hand against the protocol classes in the shape the Thrift compiler generates (as in the report's
 * probe, which had no compiler either): a processor, a blocking call and an async client.
 */
final class Calc {

    static final TProtocolFactory PROTOCOL = new TBinaryProtocol.Factory();
    static final String LOOPBACK = InetAddress.getLoopbackAddress().getHostAddress();

    private Calc() { /* static helpers */ }

    /** The server side of add, answering after {@code delayMs}. */
    static final class Processor implements TProcessor {
        private final int delayMs;

        Processor(int delayMs) {
            this.delayMs = delayMs;
        }

        @Override
        public void process(TProtocol in, TProtocol out) throws TException {
            TMessage msg = in.readMessageBegin();
            in.readStructBegin();
            int a = 0;
            int b = 0;
            while (true) {
                TField f = in.readFieldBegin();
                if (f.type == TType.STOP) {
                    break;
                }
                if (f.id == 1 && f.type == TType.I32) {
                    a = in.readI32();
                } else if (f.id == 2 && f.type == TType.I32) {
                    b = in.readI32();
                } else {
                    TProtocolUtil.skip(in, f.type);
                }
                in.readFieldEnd();
            }
            in.readStructEnd();
            in.readMessageEnd();
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            out.writeMessageBegin(new TMessage(msg.name, TMessageType.REPLY, msg.seqid));
            out.writeStructBegin(new TStruct("add_result"));
            out.writeFieldBegin(new TField("success", TType.I32, (short) 0));
            out.writeI32(a + b);
            out.writeFieldEnd();
            out.writeFieldStop();
            out.writeStructEnd();
            out.writeMessageEnd();
            out.getTransport().flush();
        }
    }

    static void writeArgs(TProtocol p, int seq, int a, int b) throws TException {
        p.writeMessageBegin(new TMessage("add", TMessageType.CALL, seq));
        p.writeStructBegin(new TStruct("add_args"));
        p.writeFieldBegin(new TField("a", TType.I32, (short) 1));
        p.writeI32(a);
        p.writeFieldEnd();
        p.writeFieldBegin(new TField("b", TType.I32, (short) 2));
        p.writeI32(b);
        p.writeFieldEnd();
        p.writeFieldStop();
        p.writeStructEnd();
        p.writeMessageEnd();
    }

    static int readResult(TProtocol p) throws TException {
        TMessage m = p.readMessageBegin();
        if (m.type == TMessageType.EXCEPTION) {
            throw TApplicationException.readFrom(p);
        }
        p.readStructBegin();
        int r = Integer.MIN_VALUE;
        while (true) {
            TField f = p.readFieldBegin();
            if (f.type == TType.STOP) {
                break;
            }
            if (f.id == 0 && f.type == TType.I32) {
                r = p.readI32();
            } else {
                TProtocolUtil.skip(p, f.type);
            }
            p.readFieldEnd();
        }
        p.readStructEnd();
        p.readMessageEnd();
        return r;
    }

    /** One blocking add on a new loopback connection, framed for the nonblocking servers. */
    static int add(int port, boolean framed, int a, int b) throws TException {
        TSocket socket = new TSocket(LOOPBACK, port, 5_000);
        try (TTransport t = framed ? new TFramedTransport(socket) : socket) {
            t.open();
            TProtocol p = PROTOCOL.getProtocol(t);
            writeArgs(p, 1, a, b);
            t.flush();
            return readResult(p);
        }
    }

    /** Async client, in the shape Thrift generates. */
    static final class AsyncClient extends TAsyncClient {
        AsyncClient(TAsyncClientManager manager, TNonblockingTransport transport) {
            super(PROTOCOL, manager, transport, 0);
        }

        void add(int a, int b, AsyncMethodCallback<Integer> callback) throws TException {
            checkReady();
            AddCall call = new AddCall(a, b, callback, this, ___transport);
            ___currentMethod = call;
            ___manager.call(call);
        }
    }

    static final class AddCall extends TAsyncMethodCall<Integer> {
        private final int a;
        private final int b;

        AddCall(int a, int b, AsyncMethodCallback<Integer> callback, TAsyncClient client, TNonblockingTransport t) {
            super(client, PROTOCOL, t, callback, false);
            this.a = a;
            this.b = b;
        }

        @Override
        public void write_args(TProtocol p) throws TException {
            writeArgs(p, 0, a, b);
        }

        @Override
        public Integer getResult() throws Exception {
            if (getState() != State.RESPONSE_READ) {
                throw new IllegalStateException("Method call not finished!");
            }
            return readResult(PROTOCOL.getProtocol(new TMemoryInputTransport(getFrameBuffer().array())));
        }
    }
}
