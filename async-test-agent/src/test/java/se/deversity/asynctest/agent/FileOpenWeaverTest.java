package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Every constructor that opens a file by name hands the file over before it runs and says when it is
 * done, with the file reached under zero, one and two other arguments (#2238).
 */
class FileOpenWeaverTest {

    private static final List<String> CALLS = new ArrayList<>();

    @TempDir
    private Path dir;

    /** Records the inserted calls in the order they ran. */
    public static class Recorder {
        /** @param append the constructor's argument */
        public static void fileAppending(boolean append) {
            CALLS.add("append=" + append);
        }

        /** @param file the constructor's first argument */
        public static void fileOpeningToWrite(Object file) {
            CALLS.add("write " + new File(file.toString()).getName());
        }

        /** @param file the constructor's first argument */
        public static void fileOpeningToRead(Object file) {
            CALLS.add("read " + new File(file.toString()).getName());
        }

        /** Says the constructor returned. */
        public static void fileOpened() {
            CALLS.add("opened");
        }
    }

    /** One call, in a class the weaver rewrites. */
    public static class Sample {
        /** Every constructor shape that empties or appends to a file. */
        public static void writes(File f) throws IOException {
            new FileOutputStream(f).close();
            new FileOutputStream(f, true).close();
            new FileOutputStream(f.getPath()).close();
            new FileOutputStream(f.getPath(), false).close();
            new FileWriter(f).close();
            new FileWriter(f, StandardCharsets.UTF_8).close();
            new FileWriter(f, StandardCharsets.UTF_8, true).close();
            new FileWriter(f.getPath(), StandardCharsets.UTF_8, false).close();
            new PrintWriter(f).close();
            new PrintWriter(f, "UTF-8").close();
            new PrintStream(f.getPath(), StandardCharsets.UTF_8).close();
        }

        /** Every constructor shape that reads one. */
        public static void reads(File f) throws IOException {
            new FileInputStream(f).close();
            new FileInputStream(f.getPath()).close();
            new FileReader(f).close();
            new FileReader(f.getPath(), StandardCharsets.UTF_8).close();
        }

        /** The same classes built on something that is no file name. */
        public static void noFile() {
            new PrintWriter(new StringWriter(), true).flush();
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8).flush();
            new PrintStream(new FileOutputStream(FileDescriptor.err), false).flush();
        }

        /** A constructor call whose last argument branches. */
        public static void branching(File f, boolean append) throws IOException {
            new FileWriter(f, append ? StandardCharsets.UTF_8 : StandardCharsets.US_ASCII, append || f.isHidden()).close();
        }
    }

    /** A stream whose file reaches the constructor through {@code super(...)}. */
    public static class Log extends FileOutputStream {
        /** @param file the file to append to */
        public Log(File file) throws IOException {
            super(file, true);
        }
    }

    @BeforeEach
    void clear() {
        CALLS.clear();
    }

    private static Class<?> woven(Class<?> type) {
        return new ByteBuddy().redefine(type).visit(FileOpenWeaver.of(Recorder.class)).make()
                .load(FileOpenWeaverTest.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
    }

    private File file() throws IOException {
        File file = dir.resolve("f.txt").toFile();
        new FileOutputStream(file).close();
        return file;
    }

    @Test
    void everyWritingConstructorIsBracketed() throws Exception {
        woven(Sample.class).getMethod("writes", File.class).invoke(null, file());

        String plain = "write f.txt, opened";
        assertEquals(String.join(", ",
                        plain, "append=true, " + plain, plain, "append=false, " + plain,
                        plain, plain, "append=true, " + plain, "append=false, " + plain,
                        plain, plain, plain),
                String.join(", ", CALLS));
    }

    @Test
    void everyReadingConstructorIsBracketed() throws Exception {
        woven(Sample.class).getMethod("reads", File.class).invoke(null, file());

        assertEquals(List.of("read f.txt", "opened", "read f.txt", "opened", "read f.txt", "opened",
                "read f.txt", "opened"), CALLS);
    }

    @Test
    void aStreamOnAnythingButAFileNameIsLeftAlone() throws Exception {
        woven(Sample.class).getMethod("noFile").invoke(null);

        assertEquals(List.of(), CALLS);
    }

    @Test
    void aBranchInTheArgumentsStillVerifies() throws Exception {
        woven(Sample.class).getMethod("branching", File.class, boolean.class).invoke(null, file(), true);

        assertEquals(List.of("append=true", "write f.txt", "opened"), CALLS);
    }

    @Test
    void aSubclassHandsItsFileOverFromItsSuperclassCall() throws Exception {
        ((FileOutputStream) woven(Log.class).getConstructor(File.class).newInstance(file())).close();

        assertEquals(List.of("append=true", "write f.txt", "opened"), CALLS);
    }

    @Test
    void aConstructorThatThrowsIsNeverSaidToHaveOpened() {
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> woven(Sample.class).getMethod("reads", File.class).invoke(null, dir.resolve("none").toFile()));

        assertInstanceOf(IOException.class, thrown.getCause());
        assertEquals(List.of("read none"), CALLS);
    }

    @Test
    void aLibraryWithoutTheHooksIsRefused() {
        assertThrows(IllegalStateException.class, () -> FileOpenWeaver.of(Object.class));
    }
}
