package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

/**
 * What a report calls a task, callback or action of the program's.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class FunctionNames {

    private FunctionNames() {
    }

    /**
     * {@return a short name for {@code function}}: the declaring class for a lambda or method reference, whose own
     * class name is a generated one, else the class name without its package.
     *
     * @param function the task, callback or action
     */
    public static String of(Object function) {
        String name = function.getClass().getName();
        int lambda = name.indexOf("$$Lambda");
        String owner = lambda >= 0 ? name.substring(0, lambda) : name;
        owner = owner.substring(owner.lastIndexOf('.') + 1);
        return lambda >= 0 ? "lambda in " + owner : owner;
    }
}
