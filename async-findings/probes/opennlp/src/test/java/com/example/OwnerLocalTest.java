package com.example;

import opennlp.tools.util.LastResultOwnerOrThreadLocal;
import se.deversity.asynctest.AsyncTest;

/** Each worker only ever reads back what it stored itself: the value lives in a ThreadLocal (or in the one owner's field). */
class OwnerLocalTest {
  static final LastResultOwnerOrThreadLocal<String> shared = new LastResultOwnerOrThreadLocal<>();
  static final ThreadLocal<String> plain = new ThreadLocal<>();

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, useVirtualThreads = false)
  void lastResult() {
    String mine = Thread.currentThread().getName();
    shared.set(mine);
    if (!mine.equals(shared.get())) throw new AssertionError("saw another thread's result");
  }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, useVirtualThreads = false)
  void plainThreadLocal() {
    String mine = Thread.currentThread().getName();
    plain.set(mine);
    if (!mine.equals(plain.get())) throw new AssertionError("saw another thread's result");
  }
}
