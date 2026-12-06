package com.example;

import se.deversity.asynctest.AsyncTest;

/** The report on OwnPacketTest without netty-socketio: each bean is created, written and read by one thread only. */
class OwnBeanTest {
    static final class Bean {
        private String name;

        void setName(String name) {
            this.name = name;
        }

        String getName() {
            return name;
        }
    }

    @AsyncTest(threads = 2, invocations = 5, detectAll = true)
    void ownBeans() {
        for (int i = 0; i < 200; i++) {
            var bean = new Bean();
            bean.setName("n");
            if (bean.getName() == null) {
                throw new AssertionError();
            }
        }
    }
}
