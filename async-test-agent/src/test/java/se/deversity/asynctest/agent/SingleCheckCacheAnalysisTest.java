package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Which methods' fields are a racy single-check cache of a primitive, read from bytecode (#1252). */
class SingleCheckCacheAnalysisTest {

    /** The methods the test names are the idiom; every other one is not. */
    @SuppressWarnings("unused")
    private static class Shapes {
        private final String text = "probe";
        private final byte[] bytes = {1, 2};
        private final int width;
        private final int height;
        private int hash;
        private volatile int published;
        private short narrow;
        private long wide;
        private boolean flag;
        private int other;
        private Shapes peer;
        private final java.util.List<String> sink = new java.util.ArrayList<>();
        private static int shared;

        Shapes(int width, int height) {
            this.width = width;
            this.height = height;
        }

        int cachesACallsResult() {
            int h = hash;
            if (h == 0) {
                h = text.hashCode();
                hash = h;
            }
            return h;
        }

        int cachesInAVolatile() {
            int h = published;
            if (h == 0) {
                published = h = 31 * text.hashCode() + text.length();
            }
            return h;
        }

        short cachesArrayElements() {
            short h = narrow;
            if (h == 0) {
                short sum = 0;
                for (byte b : bytes) {
                    sum = (short) (31 * sum + b);
                }
                narrow = sum;
                h = sum;
            }
            return h;
        }

        int cachesFinalFields() {
            int h = hash;
            if (h == 0) {
                h = 31 * width + height;
                hash = h;
            }
            return h;
        }

        int cachesAndReturnsEarly() {
            int h = hash;
            if (h != 0) {
                return h;
            }
            h = text.hashCode();
            hash = h;
            return h;
        }

        int cachesInTheReturn() {
            int h = hash;
            return h != 0 ? h : (hash = text.hashCode());
        }

        int cachesWithASentinel() {
            int h = hash;
            if (h == -1) {
                h = text.hashCode();
                if (h == -1) {
                    h = -2;
                }
                hash = h;
            }
            return h;
        }

        int startsOnceAndAnswersWhatItSaw() {
            int s = hash;
            if (s == 0) {
                hash = text.length();
                sink.clear();
            }
            return s;
        }

        int startsOnceAndAnswersTheNewState() {
            int s = hash;
            if (s == 0) {
                s = text.length();
                hash = s;
                sink.clear();
            }
            return s;
        }

        int startsOnceAndDropsTheAnswer() {
            int s = hash;
            if (s == 0) {
                s = text.length();
                hash = s;
                sink.add("started");
            }
            return s;
        }

        int startsOnceAndKeepsAHandle() {
            int s = hash;
            if (s == 0) {
                s = text.length();
                hash = s;
                other = text.hashCode();
            }
            return s;
        }

        int storesTheNextAndReturnsTheOld() {
            int old = hash;
            hash = text.length();
            return old;
        }

        int storesOnEverySide() {
            int h = hash;
            int next = h == 0 ? text.length() : text.hashCode();
            hash = next;
            return h == 0 ? next : h;
        }

        int advancesFromTheStateItSaw() {
            int s = hash;
            if (s == 2) {
                return s;
            }
            int next = s == 0 ? text.length() : text.hashCode();
            hash = next;
            return next;
        }

        int countsUpToTheValueRead() {
            int c = hash;
            int next = text.length();
            for (int i = 0; i < c; i++) {
                next++;
            }
            hash = next;
            return c > next ? c : next;
        }

        int returnsAnotherComputedValue() {
            int h = hash;
            if (h == 0) {
                h = text.hashCode();
                hash = h;
                h = text.length();
            }
            return h;
        }

        int computesInATry() {
            int h = hash;
            if (h == 0) {
                try {
                    h = Integer.parseInt(text);
                } catch (NumberFormatException e) {
                    h = text.length();
                }
                hash = h;
            }
            return h;
        }

        int startsTheLoopFromTheValueRead() {
            int h = hash;
            if (h == 0) {
                for (byte b : bytes) {
                    h = 31 * h + b;
                }
                hash = h;
            }
            return h;
        }

        int counts() {
            int c = hash;
            hash = c + text.length();
            return c;
        }

        int readsTheFieldTwice() {
            if (hash == 0) {
                hash = text.hashCode();
            }
            return hash;
        }

        int computesThroughThis() {
            int h = hash;
            if (h == 0) {
                h = bumped();
                hash = h;
            }
            return h;
        }

        private int bumped() {
            return hash + 1;
        }

        int computesFromThisInAnArray() {
            int h = hash;
            if (h == 0) {
                h = java.util.Arrays.hashCode(new Object[] {this});
                hash = h;
            }
            return h;
        }

        int storesAConstant() {
            int h = hash;
            if (h == 0) {
                h = 1;
                hash = h;
            }
            return h;
        }

        int storesOneOfTwoConstants() {
            int h = hash;
            if (h == 0) {
                h = text.isEmpty() ? 1 : 2;
                hash = h;
            }
            return h;
        }

        int storesItsArgument(int given) {
            int h = hash;
            if (h == 0) {
                h = given;
                hash = h;
            }
            return h;
        }

        int answersSomethingElse() {
            int h = hash;
            if (h == 0) {
                hash = text.hashCode();
                return 1;
            }
            return 0;
        }

        void returnsNothing() {
            if (hash == 0) {
                hash = text.hashCode();
            }
        }

        int cachedInAPeer() {
            int h = peer.hash;
            if (h == 0) {
                h = text.hashCode();
                peer.hash = h;
            }
            return h;
        }

        int readsOneObjectAndWritesAnother() {
            int h = hash;
            if (h == 0) {
                h = text.hashCode();
                peer.hash = h;
            }
            return h;
        }

        int swapsTwoFields() {
            int h = hash;
            if (h == 0) {
                h = other + text.length();
                hash = h;
                other = text.length();
            }
            return h;
        }

        int handsTheReadOn() {
            int h = hash;
            other = h;
            if (h == 0) {
                h = text.hashCode();
                hash = h;
            }
            return h;
        }

        long tearsOn32Bits() {
            long h = wide;
            if (h == 0) {
                h = text.hashCode();
                wide = h;
            }
            return h;
        }

        boolean isAFlag() {
            boolean f = flag;
            if (!f) {
                f = text.isEmpty();
                flag = f;
            }
            return f;
        }

        int isStatic() {
            int h = shared;
            if (h == 0) {
                h = text.hashCode();
                shared = h;
            }
            return h;
        }
    }

    @Test
    void onlyTheIdiomIsACache() throws IOException {
        Map<String, Set<String>> byName = SingleCheckCacheAnalysis.cachesByMethod(bytesOf(Shapes.class))
                .entrySet().stream()
                .collect(Collectors.toMap(e -> e.getKey().substring(0, e.getKey().indexOf('(')),
                        Map.Entry::getValue));

        assertEquals(Map.of("cachesACallsResult", Set.of("hash"),
                "cachesFinalFields", Set.of("hash"),
                "cachesAndReturnsEarly", Set.of("hash"),
                "cachesInTheReturn", Set.of("hash"),
                "cachesWithASentinel", Set.of("hash"),
                "cachesInAVolatile", Set.of("published"),
                "cachesArrayElements", Set.of("narrow")), byName);
    }

    private static byte[] bytesOf(Class<?> type) throws IOException {
        try (InputStream in = type.getResourceAsStream(
                type.getName().substring(type.getName().lastIndexOf('.') + 1) + ".class")) {
            assertNotNull(in, "the class file of " + type);
            return in.readAllBytes();
        }
    }
}
