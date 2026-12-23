package com.example.unwoven.commons.pool2;

/**
 * Stands in for commons-pool2's {@code ObjectPool} interface, through which Tomcat's and dbcp2's
 * {@code BasicDataSource} borrow and return (#2121). A call typed by it is {@code INVOKEINTERFACE}
 * and may reach any implementation, so the weaver's hooks confirm the pool's class at run time.
 *
 * @param <T> the pooled type
 */
public interface ObjectPool<T> {

    /** @return an idle object, or {@code null} when every object is out on loan */
    T borrowObject();

    /** @param object an object this pool lent, given back */
    void returnObject(T object);
}
