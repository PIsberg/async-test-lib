package com.example;

import org.apache.thrift.server.TThreadedSelectorServer;

/** Patched control: an interrupt of the serve() thread stops the IO threads instead of orphaning them. */
public class FixedSelectorServer extends TThreadedSelectorServer {
  public FixedSelectorServer(Args args) {
    super(args);
  }

  @Override
  protected void joinThreads() throws InterruptedException {
    try {
      super.joinThreads();
    } catch (InterruptedException e) {
      stop();
      super.joinThreads();
      Thread.currentThread().interrupt();
    }
  }
}
