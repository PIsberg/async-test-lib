package com.example;

import org.apache.thrift.server.TThreadPoolServer;

/** Patched control: a stop() that arrives before preServe() ran is not forgotten. */
public class FixedPoolServer extends TThreadPoolServer {
  private volatile boolean stopRequested;

  public FixedPoolServer(Args args) {
    super(args);
  }

  @Override
  protected boolean preServe() {
    boolean ok = super.preServe(); // resets stopped_ to false
    if (stopRequested) {
      stopped_ = true;
    }
    return ok;
  }

  @Override
  public void stop() {
    stopRequested = true;
    super.stop();
  }
}
