package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.matcher.ElementMatcher;

import static net.bytebuddy.matcher.ElementMatchers.isEquals;
import static net.bytebuddy.matcher.ElementMatchers.isGetter;
import static net.bytebuddy.matcher.ElementMatchers.isHashCode;
import static net.bytebuddy.matcher.ElementMatchers.isSetter;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.isToString;
import static net.bytebuddy.matcher.ElementMatchers.isVirtual;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

/**
 * Tells the library that a method of an object was called, so that a call on a pooled object its
 * caller gave back is a use after return (#2207).
 *
 * <p>With {@code fields=true} the object's field accesses say so. The other modes weave its getters
 * and setters (#2201), and {@code session.query(...)} on a returned session went unseen. This puts
 * an {@code ALOAD 0}, an {@code LDC} of {@code declaringClass.method} and a call of
 * {@code TelemetryRegistry.methodEntered(Object, String)} first in each method that
 * {@link #MAY_BE_A_USE} matches: nothing is left on the stack and no branch is added. The library
 * reads one volatile flag there until a confirmed pool has lent an object.
 *
 * <p>The hook sits in the called method, not at its call sites, so it covers the classes
 * {@code includes=} names, as the accessors do, and not a driver's connection the agent leaves alone.
 */
final class PooledUseWeaver {

    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";
    private static final String HOOK = "methodEntered";

    /**
     * The methods whose call is a use of the object. Getters and setters are told to the library
     * already. A private or synthetic method runs on behalf of another. {@code toString},
     * {@code equals}, {@code hashCode} and {@code compareTo} name or compare an object, as a log line
     * or a sorted registry does with one that was given back, {@code finalize} is the collector's, and {@code close()} may be called twice, the
     * first of which is often what returned the object.
     */
    static final ElementMatcher.Junction<MethodDescription> MAY_BE_A_USE =
            isVirtual()
                    .and(not(isSynthetic()))
                    .and(not(isGetter()))
                    .and(not(isSetter()))
                    .and(not(isToString().or(isEquals()).or(isHashCode())
                            .or(named("compareTo").and(takesArguments(1)))))
                    .and(not(named("close").or(named("finalize")).and(takesNoArguments())));

    private PooledUseWeaver() {
    }

    /**
     * {@return the weaving, for every declared method of a matched type; {@code maxStack} recomputed}
     *
     * @param registry the library's telemetry sink; one without the hook is a version skew between
     *                 agent and library, refused here rather than woven into every method, where it
     *                 would fail in user code
     */
    static AsmVisitorWrapper of(Class<?> registry) {
        try {
            registry.getMethod(HOOK, Object.class, String.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no " + HOOK + "(Object, String) on " + registry.getName()
                    + "; agent and library versions disagree", e);
        }
        return new AsmVisitorWrapper.ForDeclaredMethods()
                .writerFlags(ClassWriter.COMPUTE_MAXS)
                .method(MAY_BE_A_USE,
                        (type, method, delegate, context, pool, writerFlags, readerFlags) ->
                                entry(delegate, type.getName() + '.' + method.getName()));
    }

    private static MethodVisitor entry(MethodVisitor delegate, String method) {
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitCode() {
                super.visitCode();
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitLdcInsn(method);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, HOOK,
                        "(Ljava/lang/Object;Ljava/lang/String;)V", false);
            }
        };
    }
}
