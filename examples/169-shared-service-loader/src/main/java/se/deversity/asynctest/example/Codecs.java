package se.deversity.asynctest.example;

import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Finds the {@link Codec} for a name.
 *
 * <p>{@link #findInTheLoader} iterates a {@link ServiceLoader} kept in a field. The loader looks
 * providers up as it is iterated and adds them to a plain list, so two requests at once can miss a
 * codec, instantiate one twice or fail with a {@code ConcurrentModificationException}.
 * {@link #find} is the fix: the codecs are loaded once, in the constructor, and the list never
 * changes.
 */
public final class Codecs {

    /** A codec found through {@code META-INF/services}. */
    public interface Codec {
        String name();
    }

    /** Told of each use of the loader, so a test can watch. */
    public interface Probe {
        Probe NONE = (loader, operation) -> { };

        void using(ServiceLoader<?> loader, String operation);
    }

    private final ServiceLoader<Codec> loader = ServiceLoader.load(Codec.class);
    private final Probe probe;
    private final List<Codec> codecs;

    public Codecs(Probe probe) {
        this.probe = probe;
        this.codecs = List.copyOf(
                ServiceLoader.load(Codec.class).stream().map(ServiceLoader.Provider::get).toList());
    }

    /** The bug: every caller iterates the one loader. */
    public Optional<Codec> findInTheLoader(String name) {
        probe.using(loader, "iterator");
        for (Codec codec : loader) {
            if (codec.name().equals(name)) {
                return Optional.of(codec);
            }
        }
        return Optional.empty();
    }

    /** The fix: an immutable list, loaded before anyone could share it. */
    public Optional<Codec> find(String name) {
        return codecs.stream().filter(codec -> codec.name().equals(name)).findFirst();
    }
}
