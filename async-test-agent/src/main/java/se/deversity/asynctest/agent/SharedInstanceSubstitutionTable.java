package se.deversity.asynctest.agent;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.security.MessageDigest;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Formatter;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.zip.Checksum;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.List;

import se.deversity.asynctest.agent.SubstitutionTable.Entry;

/** The rows for JDK objects that must not be shared between threads, whose hooks are {@code AgentSharedInstanceHooks}. */
final class SharedInstanceSubstitutionTable {

    private SharedInstanceSubstitutionTable() {
    }

    /**
     * The shared-instance table: JDK types that keep mutable state and are not thread safe.
     *
     * <p>Each of these is routinely cached in a static field because constructing one is
     * expensive, which is exactly how a confined object becomes a shared one. The detectors that
     * report them were reachable only by a hand-written {@code record} call, so the library could
     * see the bug only when the test author already suspected it.
     *
     * <p>The receiver types are concrete and free of thread-safe subclasses on purpose. A call
     * site holding a {@code ThreadLocalRandom} through a {@code Random} reference is the standing
     * counter-example, and it is why {@code Random} is not in this table: substituting there would
     * record instances that were safe all along.
     */
    static final List<Entry> SHARED_INSTANCE_ENTRIES = SubstitutionTable.withNarrowed(withZlibClose(List.of(
            Entry.call(SimpleDateFormat.class, "format", "format", Date.class),
            Entry.call(SimpleDateFormat.class, "parse", "parse", String.class),
            Entry.call(SimpleDateFormat.class, "parse", "parse",
                    String.class, java.text.ParsePosition.class),
            // The same three calls reached through DateFormat, which is how library code holds a
            // SimpleDateFormat: Jackson keeps them in DateFormat fields, and an owner that is the
            // supertype matched none of the entries above (#542). Listed after them so that a call
            // whose owner is SimpleDateFormat keeps its own hook. DateFormat has stateless and
            // synchronized subclasses too, so these hooks record only a SimpleDateFormat receiver.
            Entry.call(java.text.DateFormat.class, "format", "format", Date.class),
            Entry.call(java.text.DateFormat.class, "parse", "parse", String.class),
            Entry.call(java.text.DateFormat.class, "parse", "parse",
                    String.class, java.text.ParsePosition.class),
            Entry.call(Matcher.class, "find", "find"),
            Entry.call(Matcher.class, "matches", "matches"),
            Entry.call(Matcher.class, "group", "group"),
            // find() then group(1) is the standard idiom, so the group-taking overloads were the
            // common path and the zero-argument one the exception (#434).
            Entry.call(Matcher.class, "group", "group", int.class),
            Entry.call(Matcher.class, "group", "group", String.class),
            Entry.call(Matcher.class, "find", "find", int.class),
            Entry.call(MessageDigest.class, "update", "update", byte[].class),
            Entry.call(MessageDigest.class, "digest", "digest"),
            Entry.call(MessageDigest.class, "digest", "digest", byte[].class),
            Entry.call(MessageDigest.class, "update", "update", byte.class),
            Entry.call(MessageDigest.class, "update", "update",
                    byte[].class, int.class, int.class),
            Entry.call(MessageDigest.class, "update", "update", ByteBuffer.class),
            Entry.call(MessageDigest.class, "digest", "digest",
                    byte[].class, int.class, int.class),
            Entry.call(Calendar.class, "get", "get", int.class),
            Entry.call(Calendar.class, "set", "set", int.class, int.class),
            // Populating a calendar by date is how calendars are actually built; the
            // one-field-at-a-time form is the rarer shape and was the only one woven (#434).
            Entry.call(Calendar.class, "set", "set", int.class, int.class, int.class),
            Entry.call(Calendar.class, "set", "set",
                    int.class, int.class, int.class, int.class, int.class),
            Entry.call(Calendar.class, "set", "set",
                    int.class, int.class, int.class, int.class, int.class, int.class),
            // Every other mutator moves the calendar too, and on the agent path none of them was
            // recorded: a shared calendar driven by add or setTime was invisible (#820). The hook
            // records each the way its effect on the fields calls for.
            Entry.call(Calendar.class, "add", "add", int.class, int.class),
            Entry.call(Calendar.class, "roll", "roll", int.class, int.class),
            Entry.call(Calendar.class, "roll", "roll", int.class, boolean.class),
            Entry.call(Calendar.class, "clear", "clear"),
            Entry.call(Calendar.class, "clear", "clear", int.class),
            Entry.call(Calendar.class, "setTime", "setTime", Date.class),
            Entry.call(Calendar.class, "setTimeInMillis", "setTimeInMillis", long.class),
            Entry.call(Calendar.class, "setTimeZone", "setTimeZone", java.util.TimeZone.class),
            // StringBuilder is final, and every append overload reads count, writes the array
            // and writes count back. The weaver matches an exact descriptor, so listing only two
            // of them left a shared builder appended to with a char - or an Object, or a
            // CharSequence - completely unobserved while the String form was seen. That was found
            // by a corpus row that had to fire and did not (#434). The remaining overloads
            // (char[], float, StringBuffer, and the three-argument forms) are still unwoven and
            // are listed in WovenOverloadCoverageTest rather than left to be rediscovered.
            // String concatenation does not reach here: javac has compiled that to
            // invokedynamic since JDK 9, so only an explicit builder a user shared is woven.
            Entry.call(StringBuilder.class, "append", "append", String.class),
            Entry.call(StringBuilder.class, "append", "append", int.class),
            Entry.call(StringBuilder.class, "append", "append", char.class),
            Entry.call(StringBuilder.class, "append", "append", long.class),
            Entry.call(StringBuilder.class, "append", "append", double.class),
            Entry.call(StringBuilder.class, "append", "append", boolean.class),
            Entry.call(StringBuilder.class, "append", "append", Object.class),
            Entry.call(StringBuilder.class, "append", "append", CharSequence.class),
            // Appends reached through Appendable, which is how a library writes to a builder the
            // caller hands it - Guava's Joiner.appendTo(StringBuilder, ...) delegates to exactly
            // these (#542). The descriptors return Appendable, so a call whose owner is
            // StringBuilder never matches them. Appendable is also StringBuffer and every Writer,
            // so the hooks record only a StringBuilder receiver.
            Entry.call(Appendable.class, "append", "append", CharSequence.class),
            Entry.call(Appendable.class, "append", "append", char.class),
            Entry.call(Appendable.class, "append", "append", CharSequence.class, int.class,
                    int.class),
            // A StringJoiner appends to an internal array with no lock, as a builder does, and is
            // final, so no thread-safe subclass can reach these hooks (#1309).
            Entry.call(java.util.StringJoiner.class, "add", "joinerAdd", CharSequence.class),
            Entry.call(java.util.StringJoiner.class, "merge", "joinerMerge", java.util.StringJoiner.class),
            Entry.call(java.util.StringJoiner.class, "setEmptyValue", "joinerSetEmptyValue",
                    CharSequence.class),
            Entry.call(java.util.StringJoiner.class, "toString", "joinerToString"),
            Entry.call(java.util.StringJoiner.class, "length", "joinerLength"),
            // A StringTokenizer and a BreakIterator each hold a cursor every call moves or reads,
            // like an iterator, and neither has a thread-safe subclass in the JDK (#1322).
            // One Iterator advanced by several threads: hasNext and next read and move one cursor,
            // whatever collection is behind it (#1309). Every for-each in a woven class compiles
            // to these two calls, so the hooks keep no state per call once the iterator has one.
            Entry.call(java.util.Iterator.class, "hasNext", "iteratorHasNext"),
            Entry.call(java.util.Iterator.class, "next", "iteratorNext"),
            Entry.call(java.util.Iterator.class, "remove", "iteratorRemove"),
            // A ServiceLoader finds and keeps its providers in plain fields while it is used, and is
            // final, so no subclass a call site could be holding is thread-safe (#2235).
            Entry.call(java.util.ServiceLoader.class, "iterator", "serviceLoaderIterator"),
            Entry.call(java.util.ServiceLoader.class, "stream", "serviceLoaderStream"),
            Entry.call(java.util.ServiceLoader.class, "findFirst", "serviceLoaderFindFirst"),
            Entry.call(java.util.ServiceLoader.class, "reload", "serviceLoaderReload"),
            Entry.call(java.util.StringTokenizer.class, "hasMoreTokens", "tokenizerHasMoreTokens"),
            Entry.call(java.util.StringTokenizer.class, "nextToken", "tokenizerNextToken"),
            Entry.call(java.util.StringTokenizer.class, "nextToken", "tokenizerNextToken", String.class),
            Entry.call(java.util.StringTokenizer.class, "hasMoreElements", "tokenizerHasMoreElements"),
            Entry.call(java.util.StringTokenizer.class, "nextElement", "tokenizerNextElement"),
            Entry.call(java.util.StringTokenizer.class, "countTokens", "tokenizerCountTokens"),
            Entry.call(java.text.BreakIterator.class, "setText", "breakSetText", String.class),
            Entry.call(java.text.BreakIterator.class, "setText", "breakSetText", java.text.CharacterIterator.class),
            Entry.call(java.text.BreakIterator.class, "first", "breakFirst"),
            Entry.call(java.text.BreakIterator.class, "last", "breakLast"),
            Entry.call(java.text.BreakIterator.class, "next", "breakNext"),
            Entry.call(java.text.BreakIterator.class, "next", "breakNext", int.class),
            Entry.call(java.text.BreakIterator.class, "previous", "breakPrevious"),
            Entry.call(java.text.BreakIterator.class, "following", "breakFollowing", int.class),
            Entry.call(java.text.BreakIterator.class, "preceding", "breakPreceding", int.class),
            Entry.call(java.text.BreakIterator.class, "current", "breakCurrent"),
            Entry.call(java.text.BreakIterator.class, "isBoundary", "breakIsBoundary", int.class),
            Entry.call(java.text.BreakIterator.class, "getText", "breakGetText"),
            // NumberFormat rather than DecimalFormat: the abstract parent is what a field is
            // usually typed as, and neither it nor any JDK subclass is thread safe.
            Entry.call(NumberFormat.class, "format", "format", double.class),
            Entry.call(NumberFormat.class, "format", "format", long.class),
            // Parsing drives the same internal state, and a utility that parses with a format the
            // caller supplies (Spring's NumberUtils.parseNumber) was invisible while only format
            // was woven (#542).
            Entry.call(NumberFormat.class, "parse", "parse", String.class),
            Entry.call(NumberFormat.class, "parse", "parse", String.class,
                    java.text.ParsePosition.class),
            // The two calls java.text.Format declares for every format. format(Object) is how a
            // BigDecimal is formatted, so on a DecimalFormat in money code it is the ordinary
            // call, and it was invisible while format(double) was woven (#1319). A call site's
            // owner is the receiver's static type, DecimalFormat or SimpleDateFormat as often
            // as Format, and each is a subtype of this entry's. Format is also the immutable
            // view of a DateTimeFormatter and any format an application wrote, so the hooks
            // record only a NumberFormat, a SimpleDateFormat or a MessageFormat receiver.
            Entry.call(java.text.Format.class, "format", "format", Object.class),
            Entry.call(java.text.Format.class, "parseObject", "parseObject", String.class),
            // MessageFormat keeps its own parse beside the two above. The static
            // MessageFormat.format(String, Object...) builds an instance per call and has a
            // different descriptor, so it matches nothing here.
            Entry.call(java.text.MessageFormat.class, "parse", "parse", String.class),
            // Mac, Signature and Cipher: every overload of the calls that feed or finish the
            // running state (#1321). init, reset, wrap and unwrap are left alone: a shared
            // primitive that is used is seen at the use.
            Entry.call(javax.crypto.Mac.class, "update", "update", byte.class),
            Entry.call(javax.crypto.Mac.class, "update", "update", byte[].class),
            Entry.call(javax.crypto.Mac.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Mac.class, "update", "update", ByteBuffer.class),
            Entry.call(javax.crypto.Mac.class, "doFinal", "doFinal"),
            Entry.call(javax.crypto.Mac.class, "doFinal", "doFinal", byte[].class),
            Entry.call(javax.crypto.Mac.class, "doFinal", "doFinal", byte[].class, int.class),
            Entry.call(java.security.Signature.class, "update", "update", byte.class),
            Entry.call(java.security.Signature.class, "update", "update", byte[].class),
            Entry.call(java.security.Signature.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(java.security.Signature.class, "update", "update", ByteBuffer.class),
            Entry.call(java.security.Signature.class, "sign", "sign"),
            Entry.call(java.security.Signature.class, "sign", "sign", byte[].class, int.class, int.class),
            Entry.call(java.security.Signature.class, "verify", "verify", byte[].class),
            Entry.call(java.security.Signature.class, "verify", "verify", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class, int.class, int.class, byte[].class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", byte[].class, int.class, int.class, byte[].class, int.class),
            Entry.call(javax.crypto.Cipher.class, "update", "update", ByteBuffer.class, ByteBuffer.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal"),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class, int.class, byte[].class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", byte[].class, int.class, int.class, byte[].class, int.class),
            Entry.call(javax.crypto.Cipher.class, "doFinal", "doFinal", ByteBuffer.class, ByteBuffer.class),
            Entry.call(javax.crypto.Cipher.class, "updateAAD", "updateAAD", byte[].class),
            Entry.call(javax.crypto.Cipher.class, "updateAAD", "updateAAD", byte[].class, int.class, int.class),
            Entry.call(javax.crypto.Cipher.class, "updateAAD", "updateAAD", ByteBuffer.class),
            // Their init, reset, wrap and unwrap calls (#1324): re-keying a shared primitive uses its
            // one state as much as feeding it, and a key-wrapping Cipher is used through nothing else.
            Entry.call(javax.crypto.Mac.class, "init", "init", java.security.Key.class),
            Entry.call(javax.crypto.Mac.class, "init", "init", java.security.Key.class, java.security.spec.AlgorithmParameterSpec.class),
            Entry.call(javax.crypto.Mac.class, "reset", "reset"),
            Entry.call(java.security.Signature.class, "initSign", "initSign", java.security.PrivateKey.class),
            Entry.call(java.security.Signature.class, "initSign", "initSign", java.security.PrivateKey.class, java.security.SecureRandom.class),
            Entry.call(java.security.Signature.class, "initVerify", "initVerify", java.security.PublicKey.class),
            Entry.call(java.security.Signature.class, "initVerify", "initVerify", java.security.cert.Certificate.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.spec.AlgorithmParameterSpec.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.spec.AlgorithmParameterSpec.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.AlgorithmParameters.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.Key.class, java.security.AlgorithmParameters.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.cert.Certificate.class),
            Entry.call(javax.crypto.Cipher.class, "init", "init", int.class, java.security.cert.Certificate.class, java.security.SecureRandom.class),
            Entry.call(javax.crypto.Cipher.class, "wrap", "wrap", java.security.Key.class),
            Entry.call(javax.crypto.Cipher.class, "unwrap", "unwrap", byte[].class, String.class, int.class),
            // An SSLEngine's two directions (#2328), each used by one thread at a time.
            Entry.call(javax.net.ssl.SSLEngine.class, "wrap", "wrap", ByteBuffer.class, ByteBuffer.class),
            Entry.call(javax.net.ssl.SSLEngine.class, "wrap", "wrap", ByteBuffer[].class, ByteBuffer.class),
            Entry.call(javax.net.ssl.SSLEngine.class, "wrap", "wrap", ByteBuffer[].class, int.class, int.class, ByteBuffer.class),
            Entry.call(javax.net.ssl.SSLEngine.class, "unwrap", "unwrap", ByteBuffer.class, ByteBuffer.class),
            Entry.call(javax.net.ssl.SSLEngine.class, "unwrap", "unwrap", ByteBuffer.class, ByteBuffer[].class),
            Entry.call(javax.net.ssl.SSLEngine.class, "unwrap", "unwrap", ByteBuffer.class, ByteBuffer[].class, int.class, int.class),
            Entry.call(Formatter.class, "format", "format", String.class, Object[].class),
            // The locale-taking overload is what an internationalised codebase calls, and it was
            // invisible while its sibling was woven (#434).
            Entry.call(Formatter.class, "format", "format",
                    Locale.class, String.class, Object[].class),
            // ByteBuffer relative reads/writes and cursor mutators. Absolute index overloads do not
            // read or advance position and are left unwoven in WovenOverloadCoverageTest.
            Entry.call(ByteBuffer.class, "get", "get"),
            Entry.call(ByteBuffer.class, "get", "get", byte[].class),
            Entry.call(ByteBuffer.class, "get", "get", byte[].class, int.class, int.class),
            Entry.call(ByteBuffer.class, "put", "put", byte.class),
            Entry.call(ByteBuffer.class, "put", "put", byte[].class),
            Entry.call(ByteBuffer.class, "put", "put", byte[].class, int.class, int.class),
            Entry.call(ByteBuffer.class, "put", "put", ByteBuffer.class),
            Entry.call(ByteBuffer.class, "getInt", "getInt"),
            Entry.call(ByteBuffer.class, "putInt", "putInt", int.class),
            Entry.call(ByteBuffer.class, "getLong", "getLong"),
            Entry.call(ByteBuffer.class, "putLong", "putLong", long.class),
            Entry.call(ByteBuffer.class, "flip", "flip"),
            Entry.call(ByteBuffer.class, "clear", "clear"),
            Entry.call(ByteBuffer.class, "rewind", "rewind"),
            Entry.call(ByteBuffer.class, "compact", "compact"),
            // CharsetEncoder and CharsetDecoder carry multi-step state machines (RESET -> CODING ->
            // END -> FLUSHED) that throw IllegalStateException or corrupt output when shared.
            Entry.call(CharsetEncoder.class, "encode", "encode", CharBuffer.class),
            Entry.call(CharsetEncoder.class, "encode", "encode",
                    CharBuffer.class, ByteBuffer.class, boolean.class),
            Entry.call(CharsetEncoder.class, "flush", "flush", ByteBuffer.class),
            Entry.call(CharsetEncoder.class, "reset", "reset"),
            Entry.call(CharsetDecoder.class, "decode", "decode", ByteBuffer.class),
            Entry.call(CharsetDecoder.class, "decode", "decode",
                    ByteBuffer.class, CharBuffer.class, boolean.class),
            Entry.call(CharsetDecoder.class, "flush", "flush", CharBuffer.class),
            Entry.call(CharsetDecoder.class, "reset", "reset"),
            // Checksum (CRC32, CRC32C, Adler32) accumulates into one unsynchronized int field.
            Entry.call(Checksum.class, "update", "update", int.class),
            Entry.call(Checksum.class, "update", "update", byte[].class),
            Entry.call(Checksum.class, "update", "update", byte[].class, int.class, int.class),
            Entry.call(Checksum.class, "update", "update", ByteBuffer.class),
            Entry.call(Checksum.class, "getValue", "getValue"),
            Entry.call(Checksum.class, "reset", "reset"),
            // Deflater and Inflater hold native zlib stream state that is not externally synchronized.
            Entry.call(Deflater.class, "setInput", "setInput", byte[].class),
            Entry.call(Deflater.class, "setInput", "setInput", byte[].class, int.class, int.class),
            Entry.call(Deflater.class, "setInput", "setInput", ByteBuffer.class),
            Entry.call(Deflater.class, "deflate", "deflate", byte[].class),
            Entry.call(Deflater.class, "deflate", "deflate", byte[].class, int.class, int.class),
            Entry.call(Deflater.class, "deflate", "deflate",
                    byte[].class, int.class, int.class, int.class),
            Entry.call(Deflater.class, "deflate", "deflate", ByteBuffer.class),
            Entry.call(Deflater.class, "deflate", "deflate", ByteBuffer.class, int.class),
            Entry.call(Deflater.class, "finish", "finish"),
            Entry.call(Deflater.class, "reset", "reset"),
            Entry.call(Deflater.class, "end", "end"),
            Entry.call(Inflater.class, "setInput", "setInput", byte[].class),
            Entry.call(Inflater.class, "setInput", "setInput", byte[].class, int.class, int.class),
            Entry.call(Inflater.class, "setInput", "setInput", ByteBuffer.class),
            Entry.call(Inflater.class, "inflate", "inflate", byte[].class),
            Entry.call(Inflater.class, "inflate", "inflate", byte[].class, int.class, int.class),
            Entry.call(Inflater.class, "inflate", "inflate", ByteBuffer.class),
            Entry.call(Inflater.class, "reset", "reset"),
            Entry.call(Inflater.class, "end", "end"),
            // SplittableRandom is final and advances its seed with a plain non-atomic += gamma.
            Entry.call(SplittableRandom.class, "nextInt", "nextInt"),
            Entry.call(SplittableRandom.class, "nextInt", "nextInt", int.class),
            Entry.call(SplittableRandom.class, "nextInt", "nextInt", int.class, int.class),
            Entry.call(SplittableRandom.class, "nextLong", "nextLong"),
            Entry.call(SplittableRandom.class, "nextLong", "nextLong", long.class),
            Entry.call(SplittableRandom.class, "nextLong", "nextLong", long.class, long.class),
            Entry.call(SplittableRandom.class, "nextDouble", "nextDouble"),
            Entry.call(SplittableRandom.class, "nextDouble", "nextDouble", double.class),
            Entry.call(SplittableRandom.class, "nextDouble", "nextDouble",
                    double.class, double.class),
            Entry.call(SplittableRandom.class, "nextBoolean", "nextBoolean"),
            Entry.call(SplittableRandom.class, "nextBytes", "nextBytes", byte[].class),
            Entry.call(SplittableRandom.class, "split", "split"),
            Entry.call(SplittableRandom.class, "split", "split",
                    RandomGenerator.SplittableGenerator.class))));

    /**
     * {@code rows} with the {@code Deflater} and {@code Inflater} {@code close()} rows, where those
     * types declare {@code close()}: JDK 25 made both {@code AutoCloseable}, and their close is
     * {@code end()} by spec, so it is the same idempotent close (#2200). Before JDK 25 a
     * {@code close()} on one is a user subclass's own, which the row would replace with {@code end()}
     * without running it (#2250 review), so it is left alone, to {@code LockOwnerCloseWeaver} like any
     * user {@code close()}.
     */
    static List<Entry> withZlibClose(List<Entry> rows) {
        return SubstitutionTable.appendedWhen(AutoCloseable.class.isAssignableFrom(Deflater.class)
                        && AutoCloseable.class.isAssignableFrom(Inflater.class),
                rows, List.of(Entry.call(Deflater.class, "close", "close"),
                        Entry.call(Inflater.class, "close", "close")));
    }

    /**
     * What {@code Headers} of the JDK's HTTP server declares itself (#2309): most handlers use nothing else of it. The rest is
     * the {@code Map} rows'. No rows where the runtime image lacks its module.
     */
    static final List<Entry> HTTP_HEADERS_ENTRIES = NarrowingTypes.httpHeaders()
            .map(headers -> List.of(
                    Entry.call(headers, "add", "headersAdd", String.class, String.class),
                    Entry.call(headers, "set", "headersSet", String.class, String.class),
                    Entry.call(headers, "getFirst", "headersGetFirst", String.class)))
            .orElse(List.of());
}
