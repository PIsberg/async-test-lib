package com.example.agentfixture;

import java.lang.invoke.MethodHandles;

/**
 * A JNI method no library provides, and a caller of it, for the native-call weaving test (#2195): the
 * woven call goes through an {@code invokedynamic}, and the {@code UnsatisfiedLinkError} the
 * unlinked method throws must reach the caller unchanged. Also hands out a lookup in this package,
 * so the downcall test can define a generated class here after the agent attached.
 */
public final class UnlinkedNatives {

    private UnlinkedNatives() {
    }

    static native int missing(int value);

    /** {@return what the unlinked native method returns; it throws instead} */
    public static int call(int value) {
        return missing(value);
    }

    /** {@return what the native {@code Base} declares returns, called as {@code Sub} inherits it; it throws instead} */
    public static int callInherited(int value) {
        return Sub.inherited(value);           // javac names Sub as the owner (#2198 review)
    }

    /** Declares a native method no library provides. */
    static class Base {
        static native int inherited(int value);
    }

    /** Inherits it without redeclaring it. */
    static final class Sub extends Base {
    }

    /** {@return a full-privilege lookup in this package} */
    public static MethodHandles.Lookup lookup() {
        return MethodHandles.lookup();
    }
}
