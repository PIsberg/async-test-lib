package com.example.agentfixture;

import java.util.List;

/** The ways a class can sit inside another, each of which only its class file's attributes record. */
public class NestedShapes {

    /** A member class. */
    public class Member {
        private int value;

        public int bump() {
            return ++value;
        }
    }

    /** {@return an object of a class declared in a method, and one of an anonymous class} */
    public List<Object> inAMethod() {
        class Local {
            private int value;

            @Override
            public String toString() {
                return "local " + ++value;
            }
        }
        return List.of(new Local(), new Object() {
            private int value;

            @Override
            public String toString() {
                return "anonymous " + ++value;
            }
        });
    }

    /** What an anonymous class in a field initializer has no enclosing method for. */
    public final Object inAField = new Object() {
        private int value;

        @Override
        public String toString() {
            return "in a field " + ++value;
        }
    };
}
