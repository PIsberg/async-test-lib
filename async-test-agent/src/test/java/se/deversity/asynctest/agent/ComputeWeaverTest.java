package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.loading.ByteArrayClassLoader;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountedCompleter;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ComputeWeaver} calls one hook at the entry of a {@code compute()} or an {@code exec()} and another however it
 * ends (#2290, #2293).
 */
class ComputeWeaverTest {

    /** What the hooks were called with, by the one test that runs. */
    private static final Queue<String> CALLED = new ConcurrentLinkedQueue<>();

    /** Stands in for the library's. */
    public static final class Hooks {
        public static void computeStarting(ForkJoinTask<?> task) {
            CALLED.add("start");
        }

        public static void computeEnded() {
            CALLED.add("end");
        }

        public static void execEnded(boolean done) {
            CALLED.add(done ? "done" : "not done");
        }

        public static void partEnded() {
            CALLED.add("part");
        }

        public static void completionStarting(CountedCompleter<?> task) {
            CALLED.add("completion");
        }

        public static void resultStarting(ForkJoinTask<?> task) {
            CALLED.add("result");
        }

        public static void settled() {
            CALLED.add("settled");
        }

        public static void resultAsked(ForkJoinTask<?> task) {
            CALLED.add("asked");
        }

        public static void polled(ForkJoinTask<?> task) {
            CALLED.add(task == null ? "polled nothing" : "polled");
        }

        public static Collection<Object> collecting(Collection<Object> tasks, Class<?> by) {
            CALLED.add("collecting " + tasks + " by " + by.getName().replaceAll(".*[.$]", ""));
            return tasks;
        }

        public static Collection<Object> collecting(Object pool, Collection<Object> tasks) {
            CALLED.add("collecting " + tasks + " of " + pool.getClass().getName().replaceAll(".*\\$", ""));
            return tasks;
        }
    }

    /** Completes itself with its way, 2 for a failure of its {@code compute()} and 3 for one of its {@code onCompletion}. */
    public static class Completer extends CountedCompleter<Integer> {
        private final int way;
        private int result;

        public Completer(Integer way) {
            super();
            this.way = way;
        }

        @Override
        public void compute() {
            if (way == 2) {
                throw new IllegalArgumentException("compute");
            }
            complete(way);
        }

        public void compute(int other) {
            result = other;
        }

        @Override
        public void onCompletion(CountedCompleter<?> last) {
            if (way == 3) {
                throw new IllegalArgumentException("onCompletion");
            }
        }

        public void onCompletion(Object other) {
            result = other.hashCode();
        }

        @Override
        protected void setRawResult(Integer value) {
            result = value;
        }

        @Override
        public Integer getRawResult() {
            return result;
        }
    }

    /** Is no {@code RecursiveTask}, and says itself whether it is done: 0 for yes, 1 for no, 2 for a failure. */
    public static class Own extends ForkJoinTask<Integer> {
        private final int way;

        public Own(Integer way) {
            this.way = way;
        }

        @Override
        public Integer getRawResult() {
            return way;
        }

        @Override
        protected void setRawResult(Integer value) {
            // there is none
        }

        @Override
        protected boolean exec() {
            if (way == 2) {
                throw new IllegalArgumentException("2");
            }
            return way == 0 || exec(way) < 0;
        }

        private int exec(int number) {
            return number;
        }

        /** What a {@code RecursiveTask} has, and the JDK does not call here. */
        protected Integer compute() {
            return way;
        }
    }

    /** Takes a task it forked out of its own queue again. */
    public static class Taking extends RecursiveTask<Integer> {
        public Taking(Integer way) {
        }

        @Override
        protected Integer compute() {
            new Empty(0).fork();
            int taken = pollNextLocalTask() == null ? 0 : 1;
            taken += pollTask() == null ? 10 : 0;
            return taken + (pollSubmission() == null ? 100 : 0);
        }
    }

    /** A pool that hands out what was put into it. */
    public static class HandingOut extends ForkJoinPool {
        public HandingOut(Integer way) {
        }

        public ForkJoinTask<?> next() {
            return pollSubmission();
        }

        public long all(Collection<ForkJoinTask<?>> tasks) {
            return 7L + drainTasksTo(tasks);
        }

        public long allByTheJdk(Collection<ForkJoinTask<?>> tasks) {
            return 7L + super.drainTasksTo(tasks);
        }
    }

    /** One further down, whose superclass inherits the method. */
    public static class HandingOn extends HandingOut {
        public HandingOn(Integer way) {
            super(way);
        }

        @Override
        protected int drainTasksTo(Collection<? super ForkJoinTask<?>> tasks) {
            return super.drainTasksTo(tasks);
        }
    }

    /** Has a method of its own by that name, which is no pool's. */
    public static class Helped extends RecursiveTask<Integer> {
        public Helped(Integer way) {
        }

        @Override
        protected Integer compute() {
            return drainTasksTo(List.of(1, 2)) + new Tank().drainTasksTo(List.of(1)) + (pollTask(this) == this ? 100 : 0);
        }

        static int drainTasksTo(Collection<?> tasks) {
            return tasks.size();
        }

        static ForkJoinTask<?> pollTask(ForkJoinTask<?> task) {
            return task;
        }
    }

    /** No pool. */
    public static final class Tank {
        int drainTasksTo(Collection<?> tasks) {
            return 10 * tasks.size();
        }
    }

    /** Returns early, late, out of a loop, a try and a synchronized block, and throws from there. */
    public static class Shapes extends RecursiveTask<Integer> {
        private final int way;
        private int finals;

        public Shapes(Integer way) {
            this.way = way;
        }

        @Override
        protected Integer compute() {
            if (way == 0) {
                return 0;
            }
            long wide = way * 2L;
            for (int i = 0; i < 10; i++) {
                String text = "" + i;
                if (i == way && way < 4) {
                    return text.length() + (int) wide;
                }
            }
            try {
                synchronized (this) {
                    if (way == 5) {
                        throw new IllegalStateException("caught");
                    }
                    if (way == 6) {
                        throw new IllegalArgumentException("not caught");
                    }
                }
                return way;
            } catch (IllegalStateException e) {
                return -5;
            } finally {
                finals++;
            }
        }

        public Integer compute(int other) {
            return other;
        }

        public Integer call() {
            return compute();
        }
    }

    /** Calls its superclass's. */
    public static class Above extends Shapes {
        public Above(Integer way) {
            super(way);
        }

        @Override
        protected synchronized Integer compute() {
            return super.compute() + 100;
        }
    }

    /** Not a task: its compute() is left alone. */
    public static class NoTask {
        public Integer compute() {
            return 1;
        }
    }

    private static byte[] woven(Class<?> type) {
        return new ByteBuddy().redefine(type).visit(ComputeWeaver.of(Hooks.class)).make().getBytes();
    }

    private static Object made(byte[] bytes, String name, Integer way) throws Exception {
        ClassLoader loader = new ByteArrayClassLoader(ComputeWeaverTest.class.getClassLoader(), Map.of(name, bytes),
                ByteArrayClassLoader.PersistenceHandler.MANIFEST);
        return loader.loadClass(name).getConstructor(Integer.class).newInstance(way);
    }

    private static Object made(Class<?> type, Integer way) throws Exception {
        ClassLoader loader = new ByteArrayClassLoader.ChildFirst(ComputeWeaverTest.class.getClassLoader(),
                Map.of(Shapes.class.getName(), woven(Shapes.class), Above.class.getName(), woven(Above.class),
                        Empty.class.getName(), woven(Empty.class), Taking.class.getName(), woven(Taking.class),
                        HandingOut.class.getName(), woven(HandingOut.class), HandingOn.class.getName(), woven(HandingOn.class),
                        Own.class.getName(), woven(Own.class), Completer.class.getName(), woven(Completer.class), Helped.class.getName(), woven(Helped.class), Tank.class.getName(), woven(Tank.class)),
                ByteArrayClassLoader.PersistenceHandler.MANIFEST);
        return loader.loadClass(type.getName()).getConstructor(Integer.class).newInstance(way);
    }

    @Test
    @DisplayName("each start has its end, whether compute() returns or throws, and its answer and exception are its own")
    void eachStartHasItsEnd() throws Exception {
        int[] expected = {0, 3, 5, 7, 4, -5};
        for (int way = 0; way < expected.length; way++) {
            CALLED.clear();
            assertEquals(expected[way], ((ForkJoinTask<?>) made(Shapes.class, way)).invoke(), "way " + way);
            assertEquals(List.of("start", "end"), List.copyOf(CALLED), "way " + way);
        }
        CALLED.clear();
        ForkJoinTask<?> failing = (ForkJoinTask<?>) made(Shapes.class, 6);
        assertThrows(IllegalArgumentException.class, failing::invoke);
        assertEquals(List.of("start", "end"), List.copyOf(CALLED));
    }

    @Test
    @DisplayName("an exec() says whether the task is done, and one that throws has its end as a compute() has")
    void anExecSaysWhetherTheTaskIsDone() throws Exception {
        CALLED.clear();
        assertEquals(0, ((ForkJoinTask<?>) made(Own.class, 0)).invoke());
        assertEquals(List.of("start", "done", "asked"), List.copyOf(CALLED));
        CALLED.clear();
        ForkJoinTask<?> unfinished = (ForkJoinTask<?>) made(Own.class, 1);
        ForkJoinPool one = new ForkJoinPool(1);
        try {
            one.execute(unfinished);
            assertTrue(one.awaitQuiescence(10, TimeUnit.SECONDS));
        } finally {
            one.shutdownNow();
        }
        assertFalse(unfinished.isDone());
        assertEquals(List.of("start", "not done"), List.copyOf(CALLED));
        CALLED.clear();
        ForkJoinTask<?> failing = (ForkJoinTask<?>) made(Own.class, 2);
        assertThrows(IllegalArgumentException.class, failing::invoke);
        assertEquals(List.of("start", "end"), List.copyOf(CALLED));
    }

    @Test
    @DisplayName("a CountedCompleter says when its compute() ends, and when it is given its result and completed")
    void aCompleterSaysWhenItIsCompleted() throws Exception {
        CALLED.clear();
        assertEquals(1, ((ForkJoinTask<?>) made(Completer.class, 1)).invoke());
        assertEquals(List.of("start", "result", "settled", "completion", "settled", "part", "asked"), List.copyOf(CALLED));
        CALLED.clear();
        ForkJoinTask<?> failing = (ForkJoinTask<?>) made(Completer.class, 2);
        assertThrows(IllegalArgumentException.class, failing::invoke);
        assertEquals(List.of("start", "end"), List.copyOf(CALLED));
        CALLED.clear();
        ForkJoinTask<?> notCompleted = (ForkJoinTask<?>) made(Completer.class, 3);
        assertThrows(IllegalArgumentException.class, notCompleted::invoke);
        assertEquals(List.of("start", "result", "settled", "completion", "settled", "end"), List.copyOf(CALLED));
        assertEquals(List.of(), hooksIn(woven(Completer.class), "compute", "(I)V"));
        assertEquals(List.of(), hooksIn(woven(Completer.class), "onCompletion", "(Ljava/lang/Object;)V"));
        assertEquals(List.of(), hooksIn(woven(Completer.class), "setRawResult", "(Ljava/lang/Object;)V"), "the bridge");
    }

    @Test
    @DisplayName("a compute() that calls its superclass's is one inside the other")
    void aSuperCallIsInside() throws Exception {
        CALLED.clear();
        assertEquals(100, ((ForkJoinTask<?>) made(Above.class, 0)).invoke());
        assertEquals(List.of("start", "start", "end", "end"), List.copyOf(CALLED));
        CALLED.clear();
        ForkJoinTask<?> failing = (ForkJoinTask<?>) made(Above.class, 6);
        assertThrows(IllegalArgumentException.class, failing::invoke);
        assertEquals(List.of("start", "start", "end", "end"), List.copyOf(CALLED));
    }

    @Test
    @DisplayName("a task that takes another out of a queue, or finds none there, says so")
    void aTaskTakenOutOfAQueueIsReported() throws Exception {
        CALLED.clear();
        ForkJoinPool one = new ForkJoinPool(1);
        try {
            assertEquals(111, one.invoke((ForkJoinTask<?>) made(Taking.class, 0)));
        } finally {
            one.shutdownNow();
        }
        assertEquals(List.of("start", "polled", "polled nothing", "polled nothing", "end"), List.copyOf(CALLED));
        assertEquals(List.of("polled"), hooksIn(woven(HandingOut.class), "next", "()Ljava/util/concurrent/ForkJoinTask;"));
    }

    @Test
    @DisplayName("a pool that drains its queue into a collection asks which to fill")
    void aDrainedQueueIsReported() throws Exception {
        CALLED.clear();
        try (ForkJoinPool pool = (ForkJoinPool) made(HandingOut.class, 0)) {
            assertEquals(7L, pool.getClass().getMethod("all", Collection.class).invoke(pool, new ArrayList<>()));
            assertEquals(7L, pool.getClass().getMethod("allByTheJdk", Collection.class).invoke(pool, new ArrayList<>()));
        }
        assertEquals(List.of("collecting [] of HandingOut", "collecting [] by ForkJoinPool"), List.copyOf(CALLED));
        CALLED.clear();
        try (ForkJoinPool pool = (ForkJoinPool) made(HandingOn.class, 0)) {
            assertEquals(7L, pool.getClass().getMethod("all", Collection.class).invoke(pool, new ArrayList<>()));
        }
        assertEquals(List.of("collecting [] of HandingOn", "collecting [] by HandingOut"), List.copyOf(CALLED));
    }

    @Test
    @DisplayName("a static method by the name of the pool's is left alone, and one of another class is only asked about")
    void aNamesakeStillVerifies() throws Exception {
        CALLED.clear();
        assertEquals(112, ((ForkJoinTask<?>) made(Helped.class, 0)).invoke());
        assertEquals(List.of("start", "collecting [1] of Tank", "end"), List.copyOf(CALLED));
    }

    @Test
    @DisplayName("only the compute() that the JDK calls is bracketed, and not its bridge")
    void otherMethodsAreLeftAlone() {
        assertEquals(List.of("computeStarting", "computeEnded", "computeEnded", "computeEnded", "computeEnded", "computeEnded"),
                hooksIn(woven(Shapes.class), "compute", "()Ljava/lang/Integer;"));
        assertEquals(List.of(), hooksIn(woven(Shapes.class), "compute", "()Ljava/lang/Object;"));
        assertEquals(List.of(), hooksIn(woven(Shapes.class), "compute", "(I)Ljava/lang/Integer;"));
        assertEquals(List.of(), hooksIn(woven(Shapes.class), "call", "()Ljava/lang/Integer;"));
        assertEquals(List.of(), hooksIn(woven(NoTask.class), "compute", "()Ljava/lang/Integer;"));
        assertEquals(List.of("computeStarting", "execEnded", "computeEnded"), hooksIn(woven(Own.class), "exec", "()Z"));
        assertEquals(List.of(), hooksIn(woven(Own.class), "exec", "(I)I"));
        assertEquals(List.of(), hooksIn(woven(Own.class), "compute", "()Ljava/lang/Integer;"));
    }

    private static List<String> hooksIn(byte[] type, String method, String signatureOfIt) {
        List<String> calls = new ArrayList<>();
        new ClassReader(type).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!method.equals(name) || !signatureOfIt.equals(descriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc, boolean isInterface) {
                        if (owner.equals(Type.getInternalName(Hooks.class))) {
                            calls.add(hook);
                        }
                    }
                };
            }
        }, 0);
        return calls;
    }

    @Test
    @DisplayName("a class file from before there were stack map frames is bracketed without one")
    void anOldClassFileStillVerifies() throws Exception {
        for (int version : new int[] {Opcodes.V1_5, Opcodes.V1_6}) {
            String name = "com.example.OldAction" + version;
            byte[] old = actionThatThrowsWhenNegative(version, name.replace('.', '/'));
            ClassFileLocator locator = new ClassFileLocator.Compound(ClassFileLocator.Simple.of(name, old),
                    ClassFileLocator.ForClassLoader.of(ComputeWeaverTest.class.getClassLoader()));
            byte[] woven = new ByteBuddy().redefine(TypePool.Default.of(locator).describe(name).resolve(), locator)
                    .visit(ComputeWeaver.of(Hooks.class)).make().getBytes();
            CALLED.clear();
            ((ForkJoinTask<?>) made(woven, name, 1)).invoke();
            assertEquals(List.of("start", "end"), List.copyOf(CALLED));
            CALLED.clear();
            ForkJoinTask<?> failing = (ForkJoinTask<?>) made(woven, name, -1);
            assertThrows(ArithmeticException.class, failing::invoke);
            assertEquals(List.of("start", "end"), List.copyOf(CALLED));
        }
    }

    /** {@code class name extends RecursiveAction}, whose {@code compute()} has a branch and no frame. */
    private static byte[] actionThatThrowsWhenNegative(int version, String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        String action = "java/util/concurrent/RecursiveAction";
        writer.visit(version, Opcodes.ACC_PUBLIC, name, null, action, null);
        writer.visitField(Opcodes.ACC_PRIVATE, "way", "I", null, null).visitEnd();
        MethodVisitor made = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/Integer;)V", null, null);
        made.visitCode();
        made.visitVarInsn(Opcodes.ALOAD, 0);
        made.visitMethodInsn(Opcodes.INVOKESPECIAL, action, "<init>", "()V", false);
        made.visitVarInsn(Opcodes.ALOAD, 0);
        made.visitVarInsn(Opcodes.ALOAD, 1);
        made.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
        made.visitFieldInsn(Opcodes.PUTFIELD, name, "way", "I");
        made.visitInsn(Opcodes.RETURN);
        made.visitMaxs(0, 0);
        made.visitEnd();
        MethodVisitor compute = writer.visitMethod(Opcodes.ACC_PROTECTED, "compute", "()V", null, null);
        compute.visitCode();
        Label negative = new Label();
        compute.visitVarInsn(Opcodes.ALOAD, 0);
        compute.visitFieldInsn(Opcodes.GETFIELD, name, "way", "I");
        compute.visitJumpInsn(Opcodes.IFLT, negative);
        compute.visitInsn(Opcodes.RETURN);
        compute.visitLabel(negative);
        compute.visitInsn(Opcodes.ICONST_1);
        compute.visitInsn(Opcodes.ICONST_0);
        compute.visitInsn(Opcodes.IDIV);
        compute.visitInsn(Opcodes.POP);
        compute.visitInsn(Opcodes.RETURN);
        compute.visitMaxs(0, 0);
        compute.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** Does nothing at all. */
    public static class Empty extends RecursiveAction {
        public Empty(Integer way) {
        }

        @Override
        protected void compute() {
        }
    }

    @Test
    @DisplayName("an empty compute() says that its handler needs a stack, for whoever reads the class next")
    void anEmptyComputeCanBeReadAgain() throws Exception {
        List<Integer> stack = new ArrayList<>();
        new ByteBuddy().redefine(Empty.class).visit(new AsmVisitorWrapper.AbstractBase() {
            @Override
            public net.bytebuddy.jar.asm.ClassVisitor wrap(TypeDescription type, net.bytebuddy.jar.asm.ClassVisitor next,
                                                          Implementation.Context context, TypePool pool,
                                                          FieldList<FieldDescription.InDefinedShape> fields, MethodList<?> methods,
                                                          int writerFlags, int readerFlags) {
                // stands after the weaver, and sees the numbers it hands on
                return ComputeWeaver.of(Hooks.class).wrap(type, new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, next) {
                    @Override
                    public net.bytebuddy.jar.asm.MethodVisitor visitMethod(int access, String name, String descriptor,
                                                                          String signature, String[] exceptions) {
                        return new net.bytebuddy.jar.asm.MethodVisitor(Opcodes.ASM9,
                                super.visitMethod(access, name, descriptor, signature, exceptions)) {
                            @Override
                            public void visitMaxs(int maxStack, int maxLocals) {
                                if ("compute".equals(name)) {
                                    stack.add(maxStack);
                                }
                                super.visitMaxs(maxStack, maxLocals);
                            }
                        };
                    }
                }, context, pool, fields, methods, writerFlags, readerFlags);
            }
        }).make();
        assertEquals(List.of(1), stack);
        CALLED.clear();
        ((ForkJoinTask<?>) made(Empty.class, 0)).invoke();
        assertEquals(List.of("start", "end"), List.copyOf(CALLED));
    }

    @Test
    void aLibraryWithoutTheHooksIsRefused() {
        assertThrows(IllegalStateException.class, () -> ComputeWeaver.of(Object.class));
    }
}
