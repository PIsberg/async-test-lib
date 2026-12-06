package com.example;

import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.apache.thrift.transport.TNonblockingTransport;

/** Hand-written stand-in for generated code: one method, add(i32 a, i32 b) returns i32. */
public final class Calc {
  private Calc() {}

  /** Number of add() calls the server side executed. */
  public static final AtomicInteger HANDLED = new AtomicInteger();
  /** Milliseconds the handler sleeps before answering. */
  public static volatile int handlerDelayMs = 0;

  public static final TProtocolFactory PROTOCOL = new TBinaryProtocol.Factory();

  public static int freePort() {
    try (ServerSocket s = new ServerSocket(0)) {
      return s.getLocalPort();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  public static class Processor implements TProcessor {
    @Override
    public void process(TProtocol in, TProtocol out) throws TException {
      TMessage msg = in.readMessageBegin();
      in.readStructBegin();
      int a = 0, b = 0;
      while (true) {
        TField f = in.readFieldBegin();
        if (f.type == TType.STOP) break;
        if (f.id == 1 && f.type == TType.I32) a = in.readI32();
        else if (f.id == 2 && f.type == TType.I32) b = in.readI32();
        else TProtocolUtil.skip(in, f.type);
        in.readFieldEnd();
      }
      in.readStructEnd();
      in.readMessageEnd();
      int d = handlerDelayMs;
      if (d > 0) {
        try {
          Thread.sleep(d);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      HANDLED.incrementAndGet();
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
      throw org.apache.thrift.TApplicationException.readFrom(p);
    }
    p.readStructBegin();
    int r = Integer.MIN_VALUE;
    while (true) {
      TField f = p.readFieldBegin();
      if (f.type == TType.STOP) break;
      if (f.id == 0 && f.type == TType.I32) r = p.readI32();
      else TProtocolUtil.skip(p, f.type);
      p.readFieldEnd();
    }
    p.readStructEnd();
    p.readMessageEnd();
    return r;
  }

  /** Blocking call on a protocol over an open transport. */
  public static int add(TProtocol p, int a, int b) throws TException {
    writeArgs(p, 1, a, b);
    p.getTransport().flush();
    return readResult(p);
  }

  /** Async client, in the shape thrift generates. */
  public static class AsyncClient extends TAsyncClient {
    public AsyncClient(TAsyncClientManager mgr, TNonblockingTransport t, long timeout) {
      super(PROTOCOL, mgr, t, timeout);
    }

    public void add(int a, int b, AsyncMethodCallback<Integer> cb) throws TException {
      checkReady();
      AddCall call = new AddCall(a, b, cb, this, ___transport);
      ___currentMethod = call;
      ___manager.call(call);
    }
  }

  public static class AddCall extends TAsyncMethodCall<Integer> {
    private final int a, b;

    AddCall(int a, int b, AsyncMethodCallback<Integer> cb, TAsyncClient c, TNonblockingTransport t) {
      super(c, PROTOCOL, t, cb, false);
      this.a = a;
      this.b = b;
    }

    @Override
    public void write_args(TProtocol p) throws TException {
      writeArgs(p, 0, a, b);
    }

    @Override
    public Integer getResult() throws Exception {
      if (getState() != State.RESPONSE_READ) throw new IllegalStateException("Method call not finished!");
      org.apache.thrift.transport.TMemoryInputTransport mem =
          new org.apache.thrift.transport.TMemoryInputTransport(getFrameBuffer().array());
      return readResult(PROTOCOL.getProtocol(mem));
    }
  }
}
