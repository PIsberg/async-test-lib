package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The file a channel was opened on, which neither {@code FileChannel} nor
 * {@code AsynchronousFileChannel} exposes (#2188).
 *
 * <p>The JDK's {@code FileChannel} implementation keeps the path it was opened with in a private
 * {@code path} field, whichever factory made it: {@code FileChannel.open},
 * {@code RandomAccessFile.getChannel()}, {@code FileInputStream.getChannel()} or
 * {@code FileOutputStream.getChannel()}. Its package is {@code sun.nio.ch}, which the agent opens to
 * this library under collection weaving; before that, or on a JDK that moves the field, the path is
 * unknown and a woven lock is not recorded. {@code AsynchronousFileChannel} keeps no path at all, so
 * the woven {@code AsynchronousFileChannel.open} remembers it here, weakly, by channel identity.
 */
final class FileChannelPaths {

    /** The JDK {@code FileChannel} implementation's private field holding the path it was opened on. */
    static final String PATH_FIELD = "path";

    /** Asynchronous channels the woven {@code open} saw, weakly keyed; neither class overrides equals. */
    private static final Map<AsynchronousFileChannel, Path> ASYNC = Collections.synchronizedMap(new WeakHashMap<>());

    private static volatile @Nullable Field path;

    private FileChannelPaths() {
    }

    /**
     * Remembers the file an asynchronous channel was opened on.
     *
     * @param channel the channel the woven {@code open} returned
     * @param file    the path it was opened with
     */
    static void opened(AsynchronousFileChannel channel, Path file) {
        ASYNC.put(channel, file);
    }

    /** {@return the file {@code channel} was opened on, or {@code null} when it is not known} */
    static @Nullable Path of(AsynchronousFileChannel channel) {
        return ASYNC.get(channel);
    }

    /** {@return the file {@code channel} was opened on, or {@code null} when it cannot be read} */
    static @Nullable Path of(FileChannel channel) {
        Field usable = field(channel.getClass());
        if (usable == null) {
            return null;
        }
        try {
            Object value = usable.get(channel);
            return value instanceof String text ? Path.of(text) : null;
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable leaves the lock unrecorded
            return null;
        }
    }

    /** {@return the field, made accessible now if {@code sun.nio.ch} has been opened since the last ask} */
    private static @Nullable Field field(Class<?> type) {
        Field known = path;
        if (known != null && known.getDeclaringClass() == type) {
            return known;
        }
        try {
            Field field = type.getDeclaredField(PATH_FIELD);
            if (field.getType() != String.class || !field.trySetAccessible()) {
                return null;
            }
            path = field;
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - a closed package or a user subclass is the usual case
            return null;
        }
    }
}
