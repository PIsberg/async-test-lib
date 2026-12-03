package com.example;

import org.apache.cayenne.PersistentObject;
import org.apache.cayenne.exp.property.NumericIdProperty;
import org.apache.cayenne.exp.property.PropertyFactory;

/** The mapped class; its one property, balance, is read and written by name. */
public class Account extends PersistentObject {
    public static final NumericIdProperty<Long> ID = PropertyFactory.createNumericId("ID", "Account", Long.class);

    private Object balance;

    @Override
    public Object readPropertyDirectly(String name) {
        return "balance".equals(name) ? balance : super.readPropertyDirectly(name);
    }

    @Override
    public void writePropertyDirectly(String name, Object value) {
        if ("balance".equals(name)) balance = value;
        else super.writePropertyDirectly(name, value);
    }
}
