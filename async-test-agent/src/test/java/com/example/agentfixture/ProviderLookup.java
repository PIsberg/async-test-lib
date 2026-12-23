package com.example.agentfixture;

import java.nio.file.spi.FileSystemProvider;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Looks file system providers up by scheme (#2235): through one cached {@code ServiceLoader}, which
 * several threads may not use at once, through one per call, and through a list loaded once. It
 * records nothing: the woven loader calls are the only feed.
 */
public final class ProviderLookup {

    private final ServiceLoader<FileSystemProvider> cached = ServiceLoader.load(FileSystemProvider.class);
    private final List<FileSystemProvider> loadedOnce = List.copyOf(
            ServiceLoader.load(FileSystemProvider.class).stream().map(ServiceLoader.Provider::get).toList());

    /** The bug: every caller iterates the one loader. */
    public boolean findInTheCachedLoader(String scheme) {
        for (FileSystemProvider provider : cached) {
            if (provider.getScheme().equals(scheme)) {
                return true;
            }
        }
        return false;
    }

    /** The same bug, with the loader handed on as an {@code Iterable} (#2239). */
    public int countInTheCachedLoader() {
        return count(cached);
    }

    /** Correct: {@link #countInTheCachedLoader} on a loader of the caller's own. */
    public int countInAFreshLoader() {
        return count(ServiceLoader.load(FileSystemProvider.class));
    }

    private static int count(Iterable<?> things) {
        int[] walked = new int[1];
        for (Object ignored : things) {
            walked[0]++;
        }
        things.forEach(thing -> walked[0]++);
        return walked[0];
    }

    /** Correct: a loader of the caller's own. */
    public boolean findInAFreshLoader(String scheme) {
        for (FileSystemProvider provider : ServiceLoader.load(FileSystemProvider.class)) {
            if (provider.getScheme().equals(scheme)) {
                return true;
            }
        }
        return false;
    }

    /** Correct: the providers, loaded before anyone shares them. */
    public boolean findInTheList(String scheme) {
        return loadedOnce.stream().anyMatch(provider -> provider.getScheme().equals(scheme));
    }

    /** Correct: the cached loader, under a lock of its own. */
    public synchronized boolean findUnderALock(String scheme) {
        return findInTheCachedLoader(scheme);
    }
}
