package com.example.regressions.cayenne;

import org.apache.cayenne.BaseDataObject;

/** The mapped entity of {@code shop.map.xml}, optimistically locked on its one attribute, balance. */
public class Account extends BaseDataObject {

    private Object balance;

    @Override
    public Object readPropertyDirectly(String name) {
        return "balance".equals(name) ? balance : super.readPropertyDirectly(name);
    }

    @Override
    public void writePropertyDirectly(String name, Object value) {
        if ("balance".equals(name)) {
            balance = value;
        } else {
            super.writePropertyDirectly(name, value);
        }
    }

    int balance() {
        return (Integer) readProperty("balance");
    }
}
