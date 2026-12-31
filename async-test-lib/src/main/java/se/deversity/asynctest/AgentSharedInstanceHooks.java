package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.SignatureException;
import java.text.DateFormat;
import java.text.Format;
import java.text.MessageFormat;
import java.text.NumberFormat;
import java.text.ParseException;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.security.DigestException;
import java.util.Date;
import java.util.Formatter;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.ServiceLoader;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.zip.Checksum;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.Mac;
import javax.crypto.ShortBufferException;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;

import se.deversity.asynctest.diagnostics.CalendarDetector;
import se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.diagnostics.JdbcConnectionSharedDetector;
import se.deversity.asynctest.diagnostics.SharedByteBufferDetector;
import se.deversity.asynctest.diagnostics.SharedCharsetCoderDetector;
import se.deversity.asynctest.diagnostics.SharedChecksumDetector;
import se.deversity.asynctest.diagnostics.SharedDecimalFormatDetector;
import se.deversity.asynctest.diagnostics.SharedDeflaterDetector;
import se.deversity.asynctest.diagnostics.SharedFormatterDetector;
import se.deversity.asynctest.diagnostics.SharedMatcherDetector;
import se.deversity.asynctest.diagnostics.SharedMessageDigestDetector;
import se.deversity.asynctest.diagnostics.SharedServiceLoaderDetector;
import se.deversity.asynctest.diagnostics.SharedSplittableRandomDetector;
import se.deversity.asynctest.diagnostics.SharedStatefulCryptoDetector;
import se.deversity.asynctest.diagnostics.SimpleDateFormatDetector;
import se.deversity.asynctest.diagnostics.SharedIteratorDetector;
import se.deversity.asynctest.diagnostics.SharedSslEngineDetector;
import se.deversity.asynctest.diagnostics.StringBuilderDetector;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Hooks for JDK types that are not thread safe and carry no way to say so.
 *
 * <h2>Why these three</h2>
 *
 * <p>{@code SimpleDateFormat}, {@code Matcher} and {@code MessageDigest} share a shape:
 * each keeps mutable parsing or digest state inside the instance, each is documented as unsafe for
 * concurrent use, and each is routinely cached in a static field because constructing one is
 * expensive. That combination is one of the oldest concurrency bugs in Java, and until now this
 * library could only see it if the test author called a {@code record} method by hand, which means
 * seeing it only when they already suspected it.
 *
 * <p>The mechanism is the one {@link AgentCollectionHooks} documents: substituting the invocation
 * with a static hook whose first parameter is the receiver hands the instance over without spilling
 * arguments, so the operand stack shape is unchanged and no member is added.
 *
 * <h2>Why the shared-instance family and not every stateful JDK type</h2>
 *
 * <p>Each entry costs a rewritten instruction in every woven method that calls it, so the table is
 * not a place to be generous. These three earn it by being both common and unambiguous: unlike
 * {@code Random}, none of them has a thread-safe subclass that a call site could be holding, so a
 * substituted call cannot be recording an instance that was safe all along. {@code ThreadLocalRandom}
 * is exactly that hazard, which is why {@code Random} is absent here.
 *
 * <p>Sharing is decided by the detector, not by this class. A hook fires on every call, and the
 * detector reports only when it has seen more than one thread touch the same instance, so a
 * confined formatter used a thousand times costs a map lookup and produces nothing.
 *
 * @since 1.10.0
 */
@AIContract(reason = "Called from bytecode the agent rewrites: the method names and erased signatures here are matched by SharedInstanceSubstitutionTable.SHARED_INSTANCE_ENTRIES and cannot change independently of it. Every hook must perform the original operation and propagate its exceptions unchanged, and must record before delegating only where the original cannot throw first - the detector's question is 'did two threads touch this instance', which a call that threw still answers. A receiver type that has thread-safe subclasses may be woven only when its hook checks the runtime type before recording: DateFormat records only a SimpleDateFormat and Appendable only a StringBuilder (#542). Without that check, Random being the standing example with ThreadLocalRandom, every substituted call site becomes a potential false positive on correct code.")
public final class AgentSharedInstanceHooks {

    private AgentSharedInstanceHooks() {
    }

    /**
     * Weaves {@code SimpleDateFormat.format(Date)}.
     *
     * @param receiver the formatter
     * @param date     the date to format
     * @return the formatted text
     */
    public static String format(SimpleDateFormat receiver, Date date) {
        ControlledSchedule.point();
        SimpleDateFormatDetector detector = AsyncTestContext.currentSimpleDateFormatDetector();
        if (detector != null) {
            detector.recordFormat(receiver, receiver.getClass().getName());
        }
        return receiver.format(date);
    }

    /**
     * Weaves {@code SimpleDateFormat.parse(String)}.
     *
     * @param receiver the formatter
     * @param source   the text to parse
     * @return the parsed date
     * @throws ParseException if the text cannot be parsed
     */
    public static Date parse(SimpleDateFormat receiver, String source) throws ParseException {
        ControlledSchedule.point();
        SimpleDateFormatDetector detector = AsyncTestContext.currentSimpleDateFormatDetector();
        if (detector != null) {
            detector.recordParse(receiver, receiver.getClass().getName());
        }
        return receiver.parse(source);
    }

    /**
     * Weaves {@code SimpleDateFormat.parse(String, ParsePosition)}.
     *
     * <p>The incremental parse, used when walking a string containing several dates. It advances
     * the position object and drives the same internal calendar the other overload does, and it
     * was not woven (#434).
     *
     * @param receiver the formatter
     * @param source   the text to parse
     * @param position where to start, updated to where parsing stopped
     * @return the parsed date, or {@code null} if the text did not match
     */
    public static Date parse(SimpleDateFormat receiver, String source, ParsePosition position) {
        ControlledSchedule.point();
        SimpleDateFormatDetector detector = AsyncTestContext.currentSimpleDateFormatDetector();
        if (detector != null) {
            detector.recordParse(receiver, receiver.getClass().getName());
        }
        return receiver.parse(source, position);
    }

    /**
     * Weaves {@code DateFormat.format(Date)}, recording only when the receiver is a
     * {@code SimpleDateFormat}.
     *
     * <p>Library code rarely holds the concrete type. Jackson builds {@code SimpleDateFormat}
     * instances and keeps them in {@code DateFormat} fields, and the weaver matches a call only
     * when its owner is the entry's type or a subtype, so none of those calls was substituted
     * (#542). {@code DateFormat} has subclasses of every kind, including stateless ones, so the
     * static type is not evidence and the runtime type is checked before recording.
     *
     * @param receiver the format
     * @param date     the date to format
     * @return the formatted text
     * @since 1.12.1
     */
    public static String format(DateFormat receiver, Date date) {
        ControlledSchedule.point();
        if (receiver instanceof SimpleDateFormat simple) {
            SimpleDateFormatDetector detector = AsyncTestContext.currentSimpleDateFormatDetector();
            if (detector != null) {
                detector.recordFormat(simple, simple.getClass().getName());
            }
        }
        return receiver.format(date);
    }

    /**
     * Weaves {@code DateFormat.parse(String)}, recording only when the receiver is a
     * {@code SimpleDateFormat}.
     *
     * @param receiver the format
     * @param source   the text to parse
     * @return the parsed date
     * @throws ParseException if the text cannot be parsed
     * @since 1.12.1
     */
    public static Date parse(DateFormat receiver, String source) throws ParseException {
        ControlledSchedule.point();
        recordDateFormatParse(receiver);
        return receiver.parse(source);
    }

    /**
     * Weaves {@code DateFormat.parse(String, ParsePosition)}, recording only when the receiver is
     * a {@code SimpleDateFormat}.
     *
     * <p>Jackson's {@code StdDateFormat} parses RFC 1123 text through exactly this call, on a
     * {@code SimpleDateFormat} it holds as a {@code DateFormat}.
     *
     * @param receiver the format
     * @param source   the text to parse
     * @param position where to start, updated to where parsing stopped
     * @return the parsed date, or {@code null} if the text did not match
     * @since 1.12.1
     */
    public static Date parse(DateFormat receiver, String source, ParsePosition position) {
        ControlledSchedule.point();
        recordDateFormatParse(receiver);
        return receiver.parse(source, position);
    }

    private static void recordDateFormatParse(DateFormat receiver) {
        if (receiver instanceof SimpleDateFormat simple) {
            SimpleDateFormatDetector detector = AsyncTestContext.currentSimpleDateFormatDetector();
            if (detector != null) {
                detector.recordParse(simple, simple.getClass().getName());
            }
        }
    }

    /**
     * Weaves {@code Matcher.find()}.
     *
     * @param receiver the matcher
     * @return whether a match was found
     */
    public static boolean find(Matcher receiver) {
        ControlledSchedule.point();
        recordMatcher(receiver);
        return receiver.find();
    }

    /**
     * Weaves {@code Matcher.matches()}.
     *
     * @param receiver the matcher
     * @return whether the whole region matched
     */
    public static boolean matches(Matcher receiver) {
        ControlledSchedule.point();
        recordMatcher(receiver);
        return receiver.matches();
    }

    /**
     * Weaves {@code Matcher.group()}.
     *
     * @param receiver the matcher
     * @return the matched subsequence
     */
    public static String group(Matcher receiver) {
        ControlledSchedule.point();
        recordMatcher(receiver);
        return receiver.group();
    }

    /**
     * Weaves {@code Matcher.group(int)}.
     *
     * <p>{@code find()} then {@code group(1)} is the standard idiom, and the group-taking overload
     * was the one not woven - so the most common way of reading a shared matcher's result was
     * unobserved while the zero-argument form was seen (#434).
     *
     * @param receiver the matcher
     * @param group    the group index
     * @return the matched subsequence
     */
    public static String group(Matcher receiver, int group) {
        ControlledSchedule.point();
        recordMatcher(receiver);
        return receiver.group(group);
    }

    /**
     * Weaves {@code Matcher.group(String)}, the named-group form of the overload above.
     *
     * @param receiver the matcher
     * @param name     the group name
     * @return the matched subsequence
     */
    public static String group(Matcher receiver, String name) {
        ControlledSchedule.point();
        recordMatcher(receiver);
        return receiver.group(name);
    }

    /**
     * Weaves {@code Matcher.find(int)}, which resets the matcher before searching.
     *
     * @param receiver the matcher
     * @param start    the index to start from
     * @return whether a match was found
     */
    public static boolean find(Matcher receiver, int start) {
        ControlledSchedule.point();
        recordMatcher(receiver);
        return receiver.find(start);
    }

    private static void recordMatcher(Matcher receiver) {
        SharedMatcherDetector detector = AsyncTestContext.currentSharedMatcherDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(), Thread.currentThread());
        }
    }

    /**
     * Weaves {@code MessageDigest.update(byte[])}.
     *
     * @param receiver the digest
     * @param input    the bytes to add
     */
    public static void update(MessageDigest receiver, byte[] input) {
        ControlledSchedule.point();
        recordDigest(receiver);
        receiver.update(input);
    }

    /**
     * Weaves {@code MessageDigest.digest()}.
     *
     * @param receiver the digest
     * @return the computed hash
     */
    public static byte[] digest(MessageDigest receiver) {
        ControlledSchedule.point();
        recordDigest(receiver);
        return receiver.digest();
    }

    /**
     * Weaves {@code MessageDigest.digest(byte[])}.
     *
     * @param receiver the digest
     * @param input    the final bytes to add before computing
     * @return the computed hash
     */
    public static byte[] digest(MessageDigest receiver, byte[] input) {
        ControlledSchedule.point();
        recordDigest(receiver);
        return receiver.digest(input);
    }

    /**
     * Weaves {@code MessageDigest.update(byte)}.
     *
     * @param receiver the digest
     * @param input    the byte to accumulate
     */
    public static void update(MessageDigest receiver, byte input) {
        ControlledSchedule.point();
        recordDigest(receiver);
        receiver.update(input);
    }

    /**
     * Weaves {@code MessageDigest.update(byte[], int, int)}, the ranged form.
     *
     * @param receiver the digest
     * @param input    the buffer to accumulate from
     * @param offset   where to start
     * @param length   how many bytes
     */
    public static void update(MessageDigest receiver, byte[] input, int offset, int length) {
        ControlledSchedule.point();
        recordDigest(receiver);
        receiver.update(input, offset, length);
    }

    /**
     * Weaves {@code MessageDigest.update(ByteBuffer)}.
     *
     * @param receiver the digest
     * @param input    the buffer to accumulate from
     */
    public static void update(MessageDigest receiver, ByteBuffer input) {
        ControlledSchedule.point();
        recordDigest(receiver);
        receiver.update(input);
    }

    /**
     * Weaves {@code MessageDigest.digest(byte[], int, int)}.
     *
     * @param receiver the digest
     * @param output   where to write the digest
     * @param offset   where to start writing
     * @param length   how much room there is
     * @return the number of bytes written
     * @throws DigestException if the output buffer is too small
     */
    public static int digest(MessageDigest receiver, byte[] output, int offset, int length)
            throws DigestException {
        ControlledSchedule.point();
        recordDigest(receiver);
        return receiver.digest(output, offset, length);
    }

    private static void recordDigest(MessageDigest receiver) {
        SharedMessageDigestDetector detector =
                AsyncTestContext.currentSharedMessageDigestDetector();
        if (detector != null) {
            // getAlgorithm() is the label a reader wants and the instance already holds it, so
            // this costs a field read rather than the string concatenation a prettier name would.
            detector.recordAccess(receiver, receiver.getAlgorithm(), Thread.currentThread());
        }
    }

    /**
     * Weaves {@code Calendar.get(int)}.
     *
     * @param receiver the calendar
     * @param field    the field to read
     * @return the field's value
     */
    public static int get(Calendar receiver, int field) {
        ControlledSchedule.point();
        CalendarDetector detector = AsyncTestContext.currentCalendarDetector();
        if (detector != null) {
            detector.recordGet(receiver, receiver.getClass().getName());
        }
        return receiver.get(field);
    }

    /**
     * Weaves {@code Calendar.set(int, int)}.
     *
     * @param receiver the calendar
     * @param field    the field to write
     * @param value    the value to write
     */
    public static void set(Calendar receiver, int field, int value) {
        ControlledSchedule.point();
        CalendarDetector detector = AsyncTestContext.currentCalendarDetector();
        if (detector != null) {
            detector.recordSet(receiver, receiver.getClass().getName());
        }
        receiver.set(field, value);
    }

    /**
     * Weaves {@code Calendar.set(int, int, int)}.
     *
     * <p>The three date-setting overloads below are how calendars are actually populated -
     * {@code set(field, value)} one field at a time is the rarer shape - and none of them was
     * woven (#434).
     *
     * @param receiver the calendar
     * @param year     the calendar year, as Calendar.YEAR takes it
     * @param month    the zero-based month, as Calendar.MONTH takes it
     * @param date     the day of month
     */
    public static void set(Calendar receiver, int year, int month, int date) {
        ControlledSchedule.point();
        recordCalendarSet(receiver);
        receiver.set(year, month, date);
    }

    /**
     * Weaves {@code Calendar.set(int, int, int, int, int)}.
     *
     * @param receiver the calendar
     * @param year     the calendar year, as Calendar.YEAR takes it
     * @param month    the zero-based month, as Calendar.MONTH takes it
     * @param date     the day of month
     * @param hour     the hour of day
     * @param minute   the minutes past the hour
     */
    public static void set(Calendar receiver, int year, int month, int date, int hour,
                           int minute) {
        ControlledSchedule.point();
        recordCalendarSet(receiver);
        receiver.set(year, month, date, hour, minute);
    }

    /**
     * Weaves {@code Calendar.set(int, int, int, int, int, int)}.
     *
     * @param receiver the calendar
     * @param year     the calendar year, as Calendar.YEAR takes it
     * @param month    the zero-based month, as Calendar.MONTH takes it
     * @param date     the day of month
     * @param hour     the hour of day
     * @param minute   the minutes past the hour
     * @param second   the seconds past the minute
     */
    public static void set(Calendar receiver, int year, int month, int date, int hour,
                           int minute, int second) {
        ControlledSchedule.point();
        recordCalendarSet(receiver);
        receiver.set(year, month, date, hour, minute, second);
    }

    private static void recordCalendarSet(Calendar receiver) {
        CalendarDetector detector = AsyncTestContext.currentCalendarDetector();
        if (detector != null) {
            detector.recordSet(receiver, receiver.getClass().getName());
        }
    }

    /**
     * Weaves {@code Calendar.add(int, int)} (#820).
     *
     * <p>Recorded with the field, so an add to a field below {@code MONTH}, which the JDK carries
     * out as a {@code setTimeInMillis}, leaves the next {@code get} a read.
     *
     * @param receiver the calendar
     * @param field    the field to add to
     * @param amount   the amount to add
     */
    public static void add(Calendar receiver, int field, int amount) {
        ControlledSchedule.point();
        CalendarDetector detector = AsyncTestContext.currentCalendarDetector();
        if (detector != null && !(amount == 0 && isGregorian(receiver))) {
            detector.recordAdd(receiver, receiver.getClass().getName(), field);
        }
        receiver.add(field, amount);
    }

    /**
     * Weaves {@code Calendar.roll(int, int)} (#820): recorded as an add that leaves the fields to
     * recompute, except on a plain {@code GregorianCalendar}, where a roll by 0 changes nothing and
     * a roll of {@code HOUR} or {@code HOUR_OF_DAY} keeps every field computed, as a
     * {@code setTime} does.
     *
     * @param receiver the calendar
     * @param field    the field to roll
     * @param amount   the signed amount to roll by
     */
    public static void roll(Calendar receiver, int field, int amount) {
        ControlledSchedule.point();
        if (!(amount == 0 && isGregorian(receiver))) {
            recordCalendarRoll(receiver, field);
        }
        receiver.roll(field, amount);
    }

    /**
     * Weaves {@code Calendar.roll(int, boolean)} (#820), recorded as {@link #roll(Calendar, int, int)} is.
     *
     * @param receiver the calendar
     * @param field    the field to roll
     * @param up       whether to roll up rather than down
     */
    public static void roll(Calendar receiver, int field, boolean up) {
        ControlledSchedule.point();
        recordCalendarRoll(receiver, field);
        receiver.roll(field, up);
    }

    /**
     * Weaves {@code Calendar.clear()} (#820): every field is left unset, so the next {@code get}
     * recomputes them, as after a {@code set}.
     *
     * @param receiver the calendar
     */
    public static void clear(Calendar receiver) {
        ControlledSchedule.point();
        recordCalendarSet(receiver);
        receiver.clear();
    }

    /**
     * Weaves {@code Calendar.clear(int)} (#820), recorded as {@link #clear(Calendar)} is.
     *
     * @param receiver the calendar
     * @param field    the field to clear
     */
    public static void clear(Calendar receiver, int field) {
        ControlledSchedule.point();
        recordCalendarSet(receiver);
        receiver.clear(field);
    }

    /**
     * Weaves {@code Calendar.setTime(Date)} (#820): a write that computes every field at once, so
     * the next {@code get} only reads.
     *
     * @param receiver the calendar
     * @param date     the time to set
     */
    public static void setTime(Calendar receiver, Date date) {
        ControlledSchedule.point();
        recordCalendarSetTime(receiver);
        receiver.setTime(date);
    }

    /**
     * Weaves {@code Calendar.setTimeInMillis(long)} (#820), recorded as {@link #setTime} is.
     *
     * @param receiver the calendar
     * @param millis   the time to set, in milliseconds since the epoch
     */
    public static void setTimeInMillis(Calendar receiver, long millis) {
        ControlledSchedule.point();
        recordCalendarSetTime(receiver);
        receiver.setTimeInMillis(millis);
    }

    /**
     * Weaves {@code Calendar.setTimeZone(TimeZone)} (#820): the fields are left to recompute in
     * the new zone, so the next {@code get} writes them, as after a {@code set}.
     *
     * @param receiver the calendar
     * @param zone     the time zone to set
     */
    public static void setTimeZone(Calendar receiver, java.util.TimeZone zone) {
        ControlledSchedule.point();
        recordCalendarSet(receiver);
        receiver.setTimeZone(zone);
    }

    /**
     * {@return whether {@code receiver} is exactly the JDK's {@code GregorianCalendar}}
     *
     * <p>Measured there (#820): an {@code add} or {@code roll} by 0 returns before touching the
     * calendar, and a roll of an hour field leaves its time and fields computed. Another calendar,
     * or a subclass that may override either, stays recorded conservatively.
     */
    private static boolean isGregorian(Calendar receiver) {
        return receiver.getClass() == GregorianCalendar.class;
    }

    /** A roll recorded by its effect: a plain Gregorian roll of an hour field computes every field. */
    private static void recordCalendarRoll(Calendar receiver, int field) {
        if (isGregorian(receiver) && (field == Calendar.HOUR || field == Calendar.HOUR_OF_DAY)) {
            recordCalendarSetTime(receiver);
        } else {
            recordCalendarAdd(receiver);
        }
    }

    private static void recordCalendarAdd(Calendar receiver) {
        CalendarDetector detector = AsyncTestContext.currentCalendarDetector();
        if (detector != null) {
            detector.recordAdd(receiver, receiver.getClass().getName());
        }
    }

    private static void recordCalendarSetTime(Calendar receiver) {
        CalendarDetector detector = AsyncTestContext.currentCalendarDetector();
        if (detector != null) {
            detector.recordSetTime(receiver, receiver.getClass().getName());
        }
    }

    /**
     * Weaves {@code StringBuilder.append(String)}.
     *
     * @param receiver the builder
     * @param value    the text to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, String value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(int)}.
     *
     * @param receiver the builder
     * @param value    the number to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, int value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(char)}.
     *
     * <p>The five overloads below carry no new argument about correctness. They exist because the
     * weaver matches an exact descriptor, so a shared builder appended to with a {@code char} was
     * invisible while the same builder appended to with a {@code String} was not - and
     * {@code append(char)} reads {@code count}, writes the array and writes {@code count} back
     * exactly as the others do. The gap was found by a corpus row that had to fire and did not
     * (#434).
     *
     * @param receiver the builder
     * @param value    the character to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, char value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(long)}.
     *
     * @param receiver the builder
     * @param value    the number to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, long value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(double)}.
     *
     * @param receiver the builder
     * @param value    the number to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, double value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(boolean)}.
     *
     * @param receiver the builder
     * @param value    the flag to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, boolean value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(Object)}.
     *
     * @param receiver the builder
     * @param value    the value to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, Object value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringBuilder.append(CharSequence)}.
     *
     * @param receiver the builder
     * @param value    the sequence to append
     * @return the builder, so the call chain is unchanged
     */
    public static StringBuilder append(StringBuilder receiver, CharSequence value) {
        ControlledSchedule.point();
        recordBuilder(receiver);
        return receiver.append(value);
    }

    /**
     * Weaves {@code StringJoiner.add(CharSequence)}: an append to the joiner's unsynchronised
     * array, recorded on the {@code STRING_BUILDER} detector as a builder's is (#1309).
     *
     * @param receiver the joiner
     * @param element  the element to add
     * @return the joiner, so the call chain is unchanged
     * @since 1.14.4
     */
    public static java.util.StringJoiner joinerAdd(java.util.StringJoiner receiver, CharSequence element) {
        ControlledSchedule.point();
        recordJoiner(receiver, true);
        return receiver.add(element);
    }

    /**
     * Weaves {@code StringJoiner.merge(StringJoiner)}: a write of the receiver and a read of the
     * joiner merged in (#1309).
     *
     * @param receiver the joiner merged into
     * @param other    the joiner whose contents are added
     * @return the receiver, so the call chain is unchanged
     * @since 1.14.4
     */
    public static java.util.StringJoiner joinerMerge(java.util.StringJoiner receiver, java.util.StringJoiner other) {
        ControlledSchedule.point();
        recordJoiner(receiver, true);
        if (other != null) {
            recordJoiner(other, false);
        }
        return receiver.merge(other);
    }

    /**
     * Weaves {@code StringJoiner.setEmptyValue(CharSequence)}, a write (#1309).
     *
     * @param receiver   the joiner
     * @param emptyValue what an empty joiner reads as
     * @return the joiner, so the call chain is unchanged
     * @since 1.14.4
     */
    public static java.util.StringJoiner joinerSetEmptyValue(java.util.StringJoiner receiver, CharSequence emptyValue) {
        ControlledSchedule.point();
        recordJoiner(receiver, true);
        return receiver.setEmptyValue(emptyValue);
    }

    /**
     * Weaves {@code StringJoiner.toString()}, a read (#1309).
     *
     * @param receiver the joiner
     * @return the joined text
     * @since 1.14.4
     */
    public static String joinerToString(java.util.StringJoiner receiver) {
        ControlledSchedule.point();
        recordJoiner(receiver, false);
        return receiver.toString();
    }

    /**
     * Weaves {@code StringJoiner.length()}, a read (#1309).
     *
     * @param receiver the joiner
     * @return the length of the joined text
     * @since 1.14.4
     */
    public static int joinerLength(java.util.StringJoiner receiver) {
        ControlledSchedule.point();
        recordJoiner(receiver, false);
        return receiver.length();
    }

    private static void recordJoiner(java.util.StringJoiner receiver, boolean write) {
        StringBuilderDetector detector = AsyncTestContext.currentStringBuilderDetector();
        if (detector != null && receiver != null) {
            if (write) {
                detector.recordJoinerAppend(receiver, receiver.getClass().getName());
            } else {
                detector.recordJoinerRead(receiver, receiver.getClass().getName());
            }
        }
    }

    /**
     * Weaves {@code StringTokenizer.hasMoreTokens()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the tokenizer
     * @return what the original call returns
     * @since 1.14.4
     */
    public static boolean tokenizerHasMoreTokens(java.util.StringTokenizer receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "hasMoreTokens");
        return receiver.hasMoreTokens();
    }

    /**
     * Weaves {@code StringTokenizer.nextToken()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the tokenizer
     * @return what the original call returns
     * @since 1.14.4
     */
    public static String tokenizerNextToken(java.util.StringTokenizer receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "nextToken");
        return receiver.nextToken();
    }

    /**
     * Weaves {@code StringTokenizer.nextToken(String)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the tokenizer
     * @param delimiters as the original call takes it
     * @return what the original call returns
     * @since 1.14.4
     */
    public static String tokenizerNextToken(java.util.StringTokenizer receiver, String delimiters) {
        ControlledSchedule.point();
        recordCursor(receiver, "nextToken");
        return receiver.nextToken(delimiters);
    }

    /**
     * Weaves {@code StringTokenizer.hasMoreElements()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the tokenizer
     * @return what the original call returns
     * @since 1.14.4
     */
    public static boolean tokenizerHasMoreElements(java.util.StringTokenizer receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "hasMoreElements");
        return receiver.hasMoreElements();
    }

    /**
     * Weaves {@code StringTokenizer.nextElement()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the tokenizer
     * @return what the original call returns
     * @since 1.14.4
     */
    public static Object tokenizerNextElement(java.util.StringTokenizer receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "nextElement");
        return receiver.nextElement();
    }

    /**
     * Weaves {@code StringTokenizer.countTokens()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the tokenizer
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int tokenizerCountTokens(java.util.StringTokenizer receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "countTokens");
        return receiver.countTokens();
    }

    /**
     * Weaves {@code BreakIterator.setText(String)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @param text as the original call takes it
     * @since 1.14.4
     */
    public static void breakSetText(java.text.BreakIterator receiver, String text) {
        ControlledSchedule.point();
        recordCursor(receiver, "setText");
        receiver.setText(text);
    }

    /**
     * Weaves {@code BreakIterator.setText(CharacterIterator)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @param text as the original call takes it
     * @since 1.14.4
     */
    public static void breakSetText(java.text.BreakIterator receiver, java.text.CharacterIterator text) {
        ControlledSchedule.point();
        recordCursor(receiver, "setText");
        receiver.setText(text);
    }

    /**
     * Weaves {@code BreakIterator.first()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakFirst(java.text.BreakIterator receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "first");
        return receiver.first();
    }

    /**
     * Weaves {@code BreakIterator.last()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakLast(java.text.BreakIterator receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "last");
        return receiver.last();
    }

    /**
     * Weaves {@code BreakIterator.next()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakNext(java.text.BreakIterator receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "next");
        return receiver.next();
    }

    /**
     * Weaves {@code BreakIterator.next(int)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @param n as the original call takes it
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakNext(java.text.BreakIterator receiver, int n) {
        ControlledSchedule.point();
        recordCursor(receiver, "next");
        return receiver.next(n);
    }

    /**
     * Weaves {@code BreakIterator.previous()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakPrevious(java.text.BreakIterator receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "previous");
        return receiver.previous();
    }

    /**
     * Weaves {@code BreakIterator.following(int)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @param offset as the original call takes it
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakFollowing(java.text.BreakIterator receiver, int offset) {
        ControlledSchedule.point();
        recordCursor(receiver, "following");
        return receiver.following(offset);
    }

    /**
     * Weaves {@code BreakIterator.preceding(int)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @param offset as the original call takes it
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakPreceding(java.text.BreakIterator receiver, int offset) {
        ControlledSchedule.point();
        recordCursor(receiver, "preceding");
        return receiver.preceding(offset);
    }

    /**
     * Weaves {@code BreakIterator.current()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @return what the original call returns
     * @since 1.14.4
     */
    public static int breakCurrent(java.text.BreakIterator receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "current");
        return receiver.current();
    }

    /**
     * Weaves {@code BreakIterator.isBoundary(int)}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @param offset as the original call takes it
     * @return what the original call returns
     * @since 1.14.4
     */
    public static boolean breakIsBoundary(java.text.BreakIterator receiver, int offset) {
        ControlledSchedule.point();
        recordCursor(receiver, "isBoundary");
        return receiver.isBoundary(offset);
    }

    /**
     * Weaves {@code BreakIterator.getText()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1322).
     *
     * @param receiver the break iterator
     * @return what the original call returns
     * @since 1.14.4
     */
    public static java.text.CharacterIterator breakGetText(java.text.BreakIterator receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "getText");
        return receiver.getText();
    }

    /**
     * Weaves {@code Iterator.hasNext()}: a read of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector once it has answered {@code true} (#1309). One that answers
     * {@code false} is not recorded: a stateless empty iterator is shared by design.
     *
     * @param receiver the iterator
     * @return what the original call returns
     * @since 1.15.0
     */
    public static boolean iteratorHasNext(java.util.Iterator<?> receiver) {
        ControlledSchedule.point();
        // A Scanner is an Iterator, and this row takes its hasNext(): bracket it for
        // CONCURRENT_CLOSE_RACE here, since a call is substituted only once (#2206).
        boolean more = receiver instanceof java.util.Scanner scanner
                ? AgentCloseHooks.scannerHasNext(scanner) : receiver.hasNext();
        // Recorded only when there was something left: an empty iterator has no cursor to share,
        // and libraries hand one stateless empty instance to every caller, Collections.emptyIterator()
        // and Jackson's and Guava's own, which the corpus showed as six threads on one Iterator.
        if (more) {
            recordCursor(receiver, "hasNext");
        }
        return more;
    }

    /**
     * Weaves {@code Iterator.next()}: a step of the instance's cursor, recorded on the
     * {@code SHARED_ITERATOR} detector before it runs (#1309).
     *
     * @param receiver the iterator
     * @return what the original call returns
     * @since 1.15.0
     */
    public static @Nullable Object iteratorNext(java.util.Iterator<?> receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "next");
        return receiver.next();
    }

    /**
     * Weaves {@code Iterator.remove()}: a step of the instance's cursor that also changes the
     * collection behind it, recorded on the {@code SHARED_ITERATOR} detector before it runs (#1309).
     *
     * @param receiver the iterator
     * @since 1.15.0
     */
    public static void iteratorRemove(java.util.Iterator<?> receiver) {
        ControlledSchedule.point();
        recordCursor(receiver, "remove");
        receiver.remove();
    }

    /**
     * Weaves {@code ServiceLoader.iterator()}, the call a for-each over a loader compiles to: the
     * iterator it returns finds providers in the loader's own unguarded state (#2235).
     *
     * @param receiver the loader
     * @return its iterator
     * @since 1.17.0
     */
    public static java.util.Iterator<?> serviceLoaderIterator(ServiceLoader<?> receiver) {
        ControlledSchedule.point();
        recordLoader(receiver, "iterator");
        return receiver.iterator();
    }

    /**
     * Weaves {@code ServiceLoader.stream()}, as {@link #serviceLoaderIterator}.
     *
     * @param receiver the loader
     * @return its stream
     * @since 1.17.0
     */
    public static java.util.stream.Stream<?> serviceLoaderStream(ServiceLoader<?> receiver) {
        ControlledSchedule.point();
        recordLoader(receiver, "stream");
        return receiver.stream();
    }

    /**
     * Weaves {@code ServiceLoader.findFirst()}, as {@link #serviceLoaderIterator}.
     *
     * @param receiver the loader
     * @return its first provider
     * @since 1.17.0
     */
    public static java.util.Optional<?> serviceLoaderFindFirst(ServiceLoader<?> receiver) {
        ControlledSchedule.point();
        recordLoader(receiver, "findFirst");
        return receiver.findFirst();
    }

    /**
     * Weaves {@code ServiceLoader.reload()}, which clears the state the other calls read (#2235).
     *
     * @param receiver the loader
     * @since 1.17.0
     */
    public static void serviceLoaderReload(ServiceLoader<?> receiver) {
        ControlledSchedule.point();
        recordLoader(receiver, "reload");
        receiver.reload();
    }

    /**
     * Records the walk of an {@code Iterable} that is a {@code ServiceLoader}: the static type at the
     * call site was the interface, or the call was {@code forEach}, so {@link AgentCollectionHooks}
     * has it (#2239). For anything else this is one type check against a final class.
     *
     * @param iterable  what is walked
     * @param operation the call made
     */
    static void loaderWalked(@Nullable Object iterable, String operation) {
        if (iterable instanceof ServiceLoader<?> loader) {
            recordLoader(loader, operation);
        }
    }

    private static void recordLoader(ServiceLoader<?> receiver, String operation) {
        SharedServiceLoaderDetector detector = AsyncTestContext.currentSharedServiceLoaderDetector();
        if (detector != null) {
            detector.recordAccess(receiver, null, operation);
        }
    }

    private static void recordCursor(Object receiver, String operation) {
        SharedIteratorDetector detector = AsyncTestContext.currentSharedIteratorDetector();
        if (detector != null && receiver != null) {
            detector.recordAccess(receiver, operation);
        }
    }

    private static void recordBuilder(StringBuilder receiver) {
        StringBuilderDetector detector = AsyncTestContext.currentStringBuilderDetector();
        if (detector != null) {
            detector.recordAppend(receiver, receiver.getClass().getName());
        }
    }

    /**
     * Weaves {@code Appendable.append(CharSequence)}, recording only when the receiver is a
     * {@code StringBuilder}.
     *
     * <p>Library code appends through {@code Appendable}: Guava's {@code Joiner.appendTo} takes a
     * {@code StringBuilder} and writes to it through that interface, so a builder shared across
     * threads and handed to Guava was never observed (#542). {@code Appendable} is also
     * {@code StringBuffer}, {@code Writer} and a dozen safe things, which is why the static type
     * alone is not evidence and the runtime type is checked before recording.
     *
     * @param receiver the appendable
     * @param value    the sequence to append
     * @return the receiver, so the call chain is unchanged
     * @throws IOException if the receiver's append throws
     * @since 1.12.1
     */
    public static Appendable append(Appendable receiver, CharSequence value) throws IOException {
        ControlledSchedule.point();
        if (receiver instanceof StringBuilder builder) {
            recordBuilder(builder);
        }
        return receiver.append(value);
    }

    /**
     * Weaves {@code Appendable.append(char)}, recording only when the receiver is a
     * {@code StringBuilder}.
     *
     * @param receiver the appendable
     * @param value    the character to append
     * @return the receiver, so the call chain is unchanged
     * @throws IOException if the receiver's append throws
     * @since 1.12.1
     */
    public static Appendable append(Appendable receiver, char value) throws IOException {
        ControlledSchedule.point();
        if (receiver instanceof StringBuilder builder) {
            recordBuilder(builder);
        }
        return receiver.append(value);
    }

    /**
     * Weaves {@code Appendable.append(CharSequence, int, int)}, recording only when the receiver
     * is a {@code StringBuilder}.
     *
     * @param receiver the appendable
     * @param value    the sequence to append from
     * @param start    the first index to append
     * @param end      the index after the last one to append
     * @return the receiver, so the call chain is unchanged
     * @throws IOException if the receiver's append throws
     * @since 1.12.1
     */
    public static Appendable append(Appendable receiver, CharSequence value, int start, int end)
            throws IOException {
        ControlledSchedule.point();
        if (receiver instanceof StringBuilder builder) {
            recordBuilder(builder);
        }
        return receiver.append(value, start, end);
    }

    /**
     * Weaves {@code NumberFormat.format(long)}.
     *
     * <p>Formatting an integral value is at least as common as formatting a {@code double}, and
     * only the {@code double} overload was woven (#434).
     *
     * @param receiver the format
     * @param value    the number to format
     * @return the formatted text
     */
    public static String format(NumberFormat receiver, long value) {
        ControlledSchedule.point();
        recordNumberFormat(receiver);
        return receiver.format(value);
    }

    /**
     * Weaves {@code NumberFormat.format(double)}, which covers {@code DecimalFormat}.
     *
     * @param receiver the format
     * @param value    the number to format
     * @return the formatted text
     */
    public static String format(NumberFormat receiver, double value) {
        ControlledSchedule.point();
        recordNumberFormat(receiver);
        return receiver.format(value);
    }

    /**
     * Weaves {@code NumberFormat.parse(String)}.
     *
     * <p>Parsing drives the same digit list and position state formatting does, and a caller that
     * hands a shared format to a parsing utility (Spring's {@code NumberUtils.parseNumber} takes
     * one) was invisible while only {@code format} was woven (#542). Every JDK
     * {@code NumberFormat} is unsafe to share, so no runtime check is needed here.
     *
     * @param receiver the format
     * @param source   the text to parse
     * @return the parsed number
     * @throws ParseException if the text cannot be parsed
     * @since 1.12.1
     */
    public static Number parse(NumberFormat receiver, String source) throws ParseException {
        ControlledSchedule.point();
        recordNumberFormat(receiver);
        return receiver.parse(source);
    }

    /**
     * Weaves {@code NumberFormat.parse(String, ParsePosition)}.
     *
     * @param receiver the format
     * @param source   the text to parse
     * @param position where to start, updated to where parsing stopped
     * @return the parsed number, or {@code null} if the text did not match
     * @since 1.12.1
     */
    public static Number parse(NumberFormat receiver, String source, ParsePosition position) {
        ControlledSchedule.point();
        recordNumberFormat(receiver);
        return receiver.parse(source, position);
    }

    /**
     * Weaves {@code Format.format(Object)}, the call every {@code java.text} format inherits.
     *
     * <p>It is how a {@code BigDecimal} or a boxed number reaches a {@code DecimalFormat} and how
     * a {@code MessageFormat} is used at all, and it was invisible while the typed overloads
     * were woven (#1319). {@code Format} is also the immutable view of a
     * {@code DateTimeFormatter} and any format an application wrote, so only a
     * {@code NumberFormat}, a {@code SimpleDateFormat} or a {@code MessageFormat} receiver is
     * recorded.
     *
     * @param receiver the format
     * @param value    the object to format
     * @return the formatted text
     * @since 1.14.3
     */
    public static String format(Format receiver, Object value) {
        ControlledSchedule.point();
        recordFormat(receiver, false);
        return receiver.format(value);
    }

    /**
     * Weaves {@code Format.parseObject(String)}; records what {@link #format(Format, Object)}
     * does.
     *
     * @param receiver the format
     * @param source   the text to parse
     * @return the parsed object
     * @throws ParseException if the text cannot be parsed
     * @since 1.14.3
     */
    public static Object parseObject(Format receiver, String source) throws ParseException {
        ControlledSchedule.point();
        recordFormat(receiver, true);
        return receiver.parseObject(source);
    }

    /**
     * Weaves {@code MessageFormat.parse(String)}.
     *
     * @param receiver the format
     * @param source   the text to parse
     * @return the parsed arguments
     * @throws ParseException if the text cannot be parsed
     * @since 1.14.3
     */
    public static Object[] parse(MessageFormat receiver, String source) throws ParseException {
        ControlledSchedule.point();
        recordFormat(receiver, true);
        return receiver.parse(source);
    }

    /** Records a call through {@code Format} with the detector the receiver's runtime type has. */
    private static void recordFormat(Format receiver, boolean parsing) {
        if (receiver instanceof NumberFormat number) {
            recordNumberFormat(number);
        } else if (receiver instanceof SimpleDateFormat simple) {
            SimpleDateFormatDetector detector = AsyncTestContext.currentSimpleDateFormatDetector();
            if (detector != null && parsing) {
                detector.recordParse(simple, simple.getClass().getName());
            } else if (detector != null) {
                detector.recordFormat(simple, simple.getClass().getName());
            }
        } else if (receiver instanceof MessageFormat) {
            SharedDecimalFormatDetector detector =
                    AsyncTestContext.currentSharedDecimalFormatDetector();
            if (detector != null) {
                detector.recordAccess(receiver, receiver.getClass().getName(),
                        Thread.currentThread());
            }
        }
    }

    private static void recordNumberFormat(NumberFormat receiver) {
        SharedDecimalFormatDetector detector =
                AsyncTestContext.currentSharedDecimalFormatDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    /**
     * Weaves {@code java.util.Formatter.format(String, Object...)}.
     *
     * @param receiver the formatter
     * @param format   the format string
     * @param args     the format arguments
     * @return the formatter, so the call chain is unchanged
     */
    @SuppressFBWarnings("FORMAT_STRING_MANIPULATION")
    // The format string is the call site's own and reaches the original method unchanged: this
    // hook replaces the invocation, it does not compose the string. SpotBugs sees a non-literal
    // format argument and cannot see that it is the same value the user already passed, so the
    // finding is true of every substitution hook and false of all of them.
    // The hook forwards the caller's format string unchanged and composes none of its own.
    @SuppressWarnings("AnnotateFormatMethod")
    public static Formatter format(Formatter receiver, String format, Object... args) {
        ControlledSchedule.point();
        recordFormatter(receiver);
        // A format after another thread's close (#2206): this row takes the call, so it is bracketed here.
        ConcurrentCloseRaceDetector closeRace = AgentCloseHooks.operationStarted(receiver, "format");
        try {
            return receiver.format(format, args);
        } finally {
            AgentCloseHooks.operationEnded(closeRace, receiver);
        }
    }

    /**
     * Weaves {@code Formatter.format(Locale, String, Object...)}.
     *
     * <p>The locale-taking overload is the one an internationalised codebase actually calls, and
     * it was invisible while its two-argument sibling was woven. Same receiver, same interleaved
     * output, different descriptor (#434).
     *
     * @param receiver the formatter
     * @param locale   the locale to format with
     * @param format   the format string
     * @param args     the format arguments
     * @return the formatter, so the call chain is unchanged
     */
    @SuppressFBWarnings("FORMAT_STRING_MANIPULATION")
    // Same reasoning as the overload above: the format string is the call site's own and reaches
    // the original method unchanged.
    @SuppressWarnings("AnnotateFormatMethod") // as above
    public static Formatter format(Formatter receiver, Locale locale, String format,
                                   Object... args) {
        ControlledSchedule.point();
        recordFormatter(receiver);
        ConcurrentCloseRaceDetector closeRace = AgentCloseHooks.operationStarted(receiver, "format");
        try {
            return receiver.format(locale, format, args);
        } finally {
            AgentCloseHooks.operationEnded(closeRace, receiver);
        }
    }

    /**
     * Called before each call on a JPA {@code EntityManager} or Hibernate {@code Session} the agent
     * weaves, with the handle: the call's thread uses it (#992). The detector checks the handle's
     * type by interface name, since the library cannot depend on JPA.
     *
     * @param handle the call's receiver
     * @since 1.13.2
     */
    public static void persistenceHandleUsed(Object handle) {
        ControlledSchedule.point();
        JdbcConnectionSharedDetector detector = AsyncTestContext.currentJdbcConnectionSharedDetector();
        if (detector != null) {
            detector.recordAccess(handle, null, Thread.currentThread());
        }
    }

    /**
     * Called before a woven {@code close()} on a persistence handle: the thread lets it go, which
     * is the per-transaction hand-off the detector excuses when no two threads held it at once
     * (#992).
     *
     * @param handle the handle being closed
     * @since 1.13.2
     */
    public static void persistenceHandleClosed(Object handle) {
        ControlledSchedule.point();
        JdbcConnectionSharedDetector detector = AsyncTestContext.currentJdbcConnectionSharedDetector();
        if (detector != null) {
            detector.recordAccess(handle, null, Thread.currentThread());
            detector.recordRelease(handle, Thread.currentThread());
        }
    }

    private static void recordFormatter(Formatter receiver) {
        SharedFormatterDetector detector = AsyncTestContext.currentSharedFormatterDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    // ---- ByteBuffer relative & cursor-mutating hooks ----

    public static byte get(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.get();
    }

    public static ByteBuffer get(ByteBuffer receiver, byte[] dst) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.get(dst);
    }

    public static ByteBuffer get(ByteBuffer receiver, byte[] dst, int offset, int length) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.get(dst, offset, length);
    }

    public static ByteBuffer put(ByteBuffer receiver, byte b) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.put(b);
    }

    public static ByteBuffer put(ByteBuffer receiver, byte[] src) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.put(src);
    }

    public static ByteBuffer put(ByteBuffer receiver, byte[] src, int offset, int length) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.put(src, offset, length);
    }

    public static ByteBuffer put(ByteBuffer receiver, ByteBuffer src) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.put(src);
    }

    public static int getInt(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.getInt();
    }

    public static ByteBuffer putInt(ByteBuffer receiver, int value) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.putInt(value);
    }

    public static long getLong(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.getLong();
    }

    public static ByteBuffer putLong(ByteBuffer receiver, long value) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.putLong(value);
    }

    public static ByteBuffer flip(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.flip();
    }

    public static ByteBuffer clear(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.clear();
    }

    public static ByteBuffer rewind(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.rewind();
    }

    public static ByteBuffer compact(ByteBuffer receiver) {
        ControlledSchedule.point();
        recordByteBuffer(receiver);
        return receiver.compact();
    }

    private static void recordByteBuffer(ByteBuffer receiver) {
        AgentIoHooks.asyncBufferAccess(receiver);
        AgentIoHooks.mappedAccess(receiver);
        SharedByteBufferDetector detector = AsyncTestContext.currentSharedByteBufferDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    // ---- CharsetEncoder / CharsetDecoder hooks ----

    public static ByteBuffer encode(CharsetEncoder receiver, CharBuffer in)
            throws CharacterCodingException {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.encode(in);
    }

    public static CoderResult encode(CharsetEncoder receiver, CharBuffer in, ByteBuffer out,
                                     boolean endOfInput) {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.encode(in, out, endOfInput);
    }

    public static CoderResult flush(CharsetEncoder receiver, ByteBuffer out) {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.flush(out);
    }

    public static CharsetEncoder reset(CharsetEncoder receiver) {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.reset();
    }

    public static CharBuffer decode(CharsetDecoder receiver, ByteBuffer in)
            throws CharacterCodingException {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.decode(in);
    }

    public static CoderResult decode(CharsetDecoder receiver, ByteBuffer in, CharBuffer out,
                                     boolean endOfInput) {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.decode(in, out, endOfInput);
    }

    public static CoderResult flush(CharsetDecoder receiver, CharBuffer out) {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.flush(out);
    }

    public static CharsetDecoder reset(CharsetDecoder receiver) {
        ControlledSchedule.point();
        recordCharsetCoder(receiver);
        return receiver.reset();
    }

    private static void recordCharsetCoder(CharsetDecoder receiver) {
        SharedCharsetCoderDetector detector = AsyncTestContext.currentSharedCharsetCoderDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    private static void recordCharsetCoder(CharsetEncoder receiver) {
        SharedCharsetCoderDetector detector = AsyncTestContext.currentSharedCharsetCoderDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    // ---- Checksum hooks ----

    public static void update(Checksum receiver, int b) {
        ControlledSchedule.point();
        recordChecksum(receiver);
        receiver.update(b);
    }

    public static void update(Checksum receiver, byte[] b) {
        ControlledSchedule.point();
        recordChecksum(receiver);
        receiver.update(b);
    }

    public static void update(Checksum receiver, byte[] b, int off, int len) {
        ControlledSchedule.point();
        recordChecksum(receiver);
        receiver.update(b, off, len);
    }

    public static void update(Checksum receiver, ByteBuffer buffer) {
        ControlledSchedule.point();
        recordChecksum(receiver);
        receiver.update(buffer);
    }

    public static long getValue(Checksum receiver) {
        ControlledSchedule.point();
        recordChecksum(receiver);
        return receiver.getValue();
    }

    public static void reset(Checksum receiver) {
        ControlledSchedule.point();
        recordChecksum(receiver);
        receiver.reset();
    }

    private static void recordChecksum(Checksum receiver) {
        SharedChecksumDetector detector = AsyncTestContext.currentSharedChecksumDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    // ---- Deflater / Inflater hooks ----
    // Each also brackets the call for CONCURRENT_CLOSE_RACE, and end() is its idempotent close (#2200).

    public static void setInput(Deflater receiver, byte[] input) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "setInput");
        try {
            receiver.setInput(input);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void setInput(Deflater receiver, byte[] input, int off, int len) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "setInput");
        try {
            receiver.setInput(input, off, len);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void setInput(Deflater receiver, ByteBuffer input) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "setInput");
        try {
            receiver.setInput(input);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int deflate(Deflater receiver, byte[] output) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "deflate");
        try {
            return receiver.deflate(output);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int deflate(Deflater receiver, byte[] output, int off, int len) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "deflate");
        try {
            return receiver.deflate(output, off, len);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int deflate(Deflater receiver, byte[] output, int off, int len, int flush) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "deflate");
        try {
            return receiver.deflate(output, off, len, flush);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int deflate(Deflater receiver, ByteBuffer output) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "deflate");
        try {
            return receiver.deflate(output);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int deflate(Deflater receiver, ByteBuffer output, int flush) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "deflate");
        try {
            return receiver.deflate(output, flush);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void finish(Deflater receiver) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "finish");
        try {
            receiver.finish();
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void reset(Deflater receiver) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "reset");
        try {
            receiver.reset();
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void end(Deflater receiver) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        // An end is idempotent, as the JDK 25 close() it backs says: closes pair with uses only (#2200).
        ConcurrentCloseRaceDetector closes = closeRaceClose(receiver);
        try {
            receiver.end();
        } finally {
            endCloseRaceClose(closes, receiver);
        }
    }

    /**
     * Weaves {@code Deflater.close()}, which JDK 25 added with {@code AutoCloseable} and specifies as
     * {@code end()} (#2200 review): the same idempotent close. On an older JDK no call site exists,
     * so only a reflective caller reaches this, and it ends the stream as that close would.
     *
     * @param receiver the stream
     */
    public static void close(Deflater receiver) {
        ControlledSchedule.point();
        AgentLockHooks.userOwnerClosing(receiver); // the close weaver never sees this call (#2250)
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceClose(receiver);
        try {
            if (ZLIB_CLOSE != null) {
                callClose(ZLIB_CLOSE, receiver);
            } else {
                receiver.end();
            }
        } finally {
            endCloseRaceClose(closes, receiver);
        }
    }

    public static void setInput(Inflater receiver, byte[] input) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "setInput");
        try {
            receiver.setInput(input);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void setInput(Inflater receiver, byte[] input, int off, int len) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "setInput");
        try {
            receiver.setInput(input, off, len);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void setInput(Inflater receiver, ByteBuffer input) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "setInput");
        try {
            receiver.setInput(input);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int inflate(Inflater receiver, byte[] output) throws DataFormatException {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "inflate");
        try {
            return receiver.inflate(output);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int inflate(Inflater receiver, byte[] output, int off, int len) throws DataFormatException {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "inflate");
        try {
            return receiver.inflate(output, off, len);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static int inflate(Inflater receiver, ByteBuffer output) throws DataFormatException {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "inflate");
        try {
            return receiver.inflate(output);
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void reset(Inflater receiver) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceOperation(receiver, "reset");
        try {
            receiver.reset();
        } finally {
            endCloseRaceOperation(closes, receiver);
        }
    }

    public static void end(Inflater receiver) {
        ControlledSchedule.point();
        recordDeflater(receiver);
        // An end is idempotent, as the JDK 25 close() it backs says: closes pair with uses only (#2200).
        ConcurrentCloseRaceDetector closes = closeRaceClose(receiver);
        try {
            receiver.end();
        } finally {
            endCloseRaceClose(closes, receiver);
        }
    }

    /**
     * Weaves {@code Inflater.close()}, which JDK 25 added with {@code AutoCloseable} and specifies as
     * {@code end()} (#2200 review): the same idempotent close. On an older JDK no call site exists,
     * so only a reflective caller reaches this, and it ends the stream as that close would.
     *
     * @param receiver the stream
     */
    public static void close(Inflater receiver) {
        ControlledSchedule.point();
        AgentLockHooks.userOwnerClosing(receiver); // the close weaver never sees this call (#2250)
        recordDeflater(receiver);
        ConcurrentCloseRaceDetector closes = closeRaceClose(receiver);
        try {
            if (ZLIB_CLOSE != null) {
                callClose(ZLIB_CLOSE, receiver);
            } else {
                receiver.end();
            }
        } finally {
            endCloseRaceClose(closes, receiver);
        }
    }

    /**
     * Starts a {@code CONCURRENT_CLOSE_RACE} operation on a {@code Deflater} or {@code Inflater}
     * (#2200), whose woven calls land here rather than in {@code AgentCloseHooks}: a call is
     * substituted once. {@return the detector, to end the operation with, or {@code null} outside a
     * run that has it}
     */
    private static @Nullable ConcurrentCloseRaceDetector closeRaceOperation(Object receiver, String operation) {
        ConcurrentCloseRaceDetector closes = closeRaceDetectorFor(receiver);
        if (closes != null) {
            closes.recordOperationStart(receiver, operation);
        }
        return closes;
    }

    /** Starts the idempotent close an {@code end()} or {@code close()} is; {@link #closeRaceOperation} for a close. */
    private static @Nullable ConcurrentCloseRaceDetector closeRaceClose(Object receiver) {
        ConcurrentCloseRaceDetector closes = closeRaceDetectorFor(receiver);
        if (closes != null) {
            closes.recordIdempotentCloseStart(receiver);
        }
        return closes;
    }

    /**
     * {@return the run's close-race detector for a {@code Deflater} or {@code Inflater} itself, or
     * {@code null}} A subclass may override {@code end()} to do anything, return the object to a pool
     * among them, so only the JDK's own classes are taken at their idempotent word (#2200 review).
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // exact classes
    private static @Nullable ConcurrentCloseRaceDetector closeRaceDetectorFor(Object receiver) {
        Class<?> type = receiver.getClass();
        return type == Deflater.class || type == Inflater.class
                ? AsyncTestContext.currentConcurrentCloseRaceDetector() : null;
    }

    /**
     * {@code AutoCloseable.close()} taking any receiver, where {@code Deflater} and {@code Inflater}
     * implement it (JDK 25 and later); {@code null} before, when no call site of their
     * {@code close()} can exist. Resolved once, so the library still compiles for JDK 21.
     */
    private static final @Nullable MethodHandle ZLIB_CLOSE = zlibClose();

    private static @Nullable MethodHandle zlibClose() {
        if (!AutoCloseable.class.isAssignableFrom(Deflater.class)
                || !AutoCloseable.class.isAssignableFrom(Inflater.class)) {
            return null;
        }
        try {
            return MethodHandles.publicLookup()
                    .findVirtual(AutoCloseable.class, "close", MethodType.methodType(void.class))
                    .asType(MethodType.methodType(void.class, Object.class));
        } catch (ReflectiveOperationException unreachable) { // NOPMD - a public interface method
            return null;
        }
    }

    /** Calls {@code close()} on {@code receiver} and hands on whatever it throws, unchanged. */
    private static void callClose(MethodHandle close, Object receiver) {
        try {
            close.invokeExact(receiver);
        } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - rethrown unchanged
            throw KotlinMutexes.rethrow(thrown);
        }
    }

    /** Ends what {@link #closeRaceClose} started, whether the close returned or threw. */
    private static void endCloseRaceClose(@Nullable ConcurrentCloseRaceDetector closes, Object receiver) {
        if (closes != null) {
            closes.recordCloseEnd(receiver);
        }
    }

    /** Ends what {@link #closeRaceOperation} started, whether the call returned or threw. */
    private static void endCloseRaceOperation(@Nullable ConcurrentCloseRaceDetector closes, Object receiver) {
        if (closes != null) {
            closes.recordOperationEnd(receiver);
        }
    }

    private static void recordDeflater(Inflater receiver) {
        SharedDeflaterDetector detector = AsyncTestContext.currentSharedDeflaterDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    private static void recordDeflater(Deflater receiver) {
        SharedDeflaterDetector detector = AsyncTestContext.currentSharedDeflaterDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(),
                    Thread.currentThread());
        }
    }

    // ---- SplittableRandom hooks ----

    public static int nextInt(SplittableRandom receiver) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextInt();
    }

    public static int nextInt(SplittableRandom receiver, int bound) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextInt(bound);
    }

    public static int nextInt(SplittableRandom receiver, int origin, int bound) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextInt(origin, bound);
    }

    public static long nextLong(SplittableRandom receiver) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextLong();
    }

    public static long nextLong(SplittableRandom receiver, long bound) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextLong(bound);
    }

    public static long nextLong(SplittableRandom receiver, long origin, long bound) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextLong(origin, bound);
    }

    public static double nextDouble(SplittableRandom receiver) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextDouble();
    }

    public static double nextDouble(SplittableRandom receiver, double bound) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextDouble(bound);
    }

    public static double nextDouble(SplittableRandom receiver, double origin, double bound) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextDouble(origin, bound);
    }

    public static boolean nextBoolean(SplittableRandom receiver) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.nextBoolean();
    }

    public static void nextBytes(SplittableRandom receiver, byte[] bytes) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        receiver.nextBytes(bytes);
    }

    public static SplittableRandom split(SplittableRandom receiver) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.split();
    }

    public static SplittableRandom split(SplittableRandom receiver,
                                         RandomGenerator.SplittableGenerator source) {
        ControlledSchedule.point();
        recordSplittableRandom(receiver);
        return receiver.split(source);
    }

    private static void recordSplittableRandom(SplittableRandom receiver) {
        SharedSplittableRandomDetector detector =
                AsyncTestContext.currentSharedSplittableRandomDetector();
        if (detector != null) {
            detector.recordAccess(receiver, receiver.getClass().getName(), "next*");
        }
    }

    // --- Mac, Signature and Cipher (#1321) --------------------------------------------------------
    //
    // Each of these keeps one running state per instance, so the calls that feed it or finish it
    // are the ones woven: update, doFinal, sign, verify and updateAAD, every overload. The init
    // calls are not: a body that only initialises a shared primitive computes nothing with it, and
    // one that goes on to use it is seen at the use. The hooks pass their arguments straight
    // through and keep none of them: they are key material, plaintext and signatures.

    /**
     * Weaves {@code Mac.update(byte)}.
     *
     * @param receiver the mac
     * @param a0 the call's {@code byte} argument, passed through
     */
    public static void update(Mac receiver, byte a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0);
    }

    /**
     * Weaves {@code Mac.update(byte[])}.
     *
     * @param receiver the mac
     * @param a0 the call's {@code byte[]} argument, passed through
     */
    public static void update(Mac receiver, byte[] a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0);
    }

    /**
     * Weaves {@code Mac.update(byte[], int, int)}.
     *
     * @param receiver the mac
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     */
    public static void update(Mac receiver, byte[] a0, int a1, int a2) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0, a1, a2);
    }

    /**
     * Weaves {@code Mac.update(ByteBuffer)}.
     *
     * @param receiver the mac
     * @param a0 the call's {@code ByteBuffer} argument, passed through
     */
    public static void update(Mac receiver, ByteBuffer a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0);
    }

    /**
     * Weaves {@code Mac.doFinal()}.
     *
     * @param receiver the mac
     * @return what the mac returned
     */
    public static byte[] doFinal(Mac receiver) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal();
    }

    /**
     * Weaves {@code Mac.doFinal(byte[])}.
     *
     * @param receiver the mac
     * @param a0 the call's {@code byte[]} argument, passed through
     * @return what the mac returned
     */
    public static byte[] doFinal(Mac receiver, byte[] a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0);
    }

    /**
     * Weaves {@code Mac.doFinal(byte[], int)}.
     *
     * @param receiver the mac
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @throws ShortBufferException as the mac throws it
     */
    public static void doFinal(Mac receiver, byte[] a0, int a1) throws ShortBufferException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.doFinal(a0, a1);
    }

    /**
     * Weaves {@code Signature.update(byte)}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code byte} argument, passed through
     * @throws SignatureException as the signature throws it
     */
    public static void update(Signature receiver, byte a0) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0);
    }

    /**
     * Weaves {@code Signature.update(byte[])}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code byte[]} argument, passed through
     * @throws SignatureException as the signature throws it
     */
    public static void update(Signature receiver, byte[] a0) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0);
    }

    /**
     * Weaves {@code Signature.update(byte[], int, int)}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @throws SignatureException as the signature throws it
     */
    public static void update(Signature receiver, byte[] a0, int a1, int a2) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0, a1, a2);
    }

    /**
     * Weaves {@code Signature.update(ByteBuffer)}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code ByteBuffer} argument, passed through
     * @throws SignatureException as the signature throws it
     */
    public static void update(Signature receiver, ByteBuffer a0) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.update(a0);
    }

    /**
     * Weaves {@code Signature.sign()}.
     *
     * @param receiver the signature
     * @return what the signature returned
     * @throws SignatureException as the signature throws it
     */
    public static byte[] sign(Signature receiver) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.sign();
    }

    /**
     * Weaves {@code Signature.sign(byte[], int, int)}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @return what the signature returned
     * @throws SignatureException as the signature throws it
     */
    public static int sign(Signature receiver, byte[] a0, int a1, int a2) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.sign(a0, a1, a2);
    }

    /**
     * Weaves {@code Signature.verify(byte[])}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code byte[]} argument, passed through
     * @return what the signature returned
     * @throws SignatureException as the signature throws it
     */
    public static boolean verify(Signature receiver, byte[] a0) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.verify(a0);
    }

    /**
     * Weaves {@code Signature.verify(byte[], int, int)}.
     *
     * @param receiver the signature
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @return what the signature returned
     * @throws SignatureException as the signature throws it
     */
    public static boolean verify(Signature receiver, byte[] a0, int a1, int a2) throws SignatureException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.verify(a0, a1, a2);
    }

    /**
     * Weaves {@code Cipher.update(byte[])}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @return what the cipher returned
     */
    public static byte[] update(Cipher receiver, byte[] a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.update(a0);
    }

    /**
     * Weaves {@code Cipher.update(byte[], int, int)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @return what the cipher returned
     */
    public static byte[] update(Cipher receiver, byte[] a0, int a1, int a2) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.update(a0, a1, a2);
    }

    /**
     * Weaves {@code Cipher.update(byte[], int, int, byte[])}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @param a3 the call's {@code byte[]} argument, passed through
     * @return what the cipher returned
     * @throws ShortBufferException as the cipher throws it
     */
    public static int update(Cipher receiver, byte[] a0, int a1, int a2, byte[] a3) throws ShortBufferException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.update(a0, a1, a2, a3);
    }

    /**
     * Weaves {@code Cipher.update(byte[], int, int, byte[], int)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @param a3 the call's {@code byte[]} argument, passed through
     * @param a4 the call's {@code int} argument, passed through
     * @return what the cipher returned
     * @throws ShortBufferException as the cipher throws it
     */
    public static int update(Cipher receiver, byte[] a0, int a1, int a2, byte[] a3, int a4) throws ShortBufferException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.update(a0, a1, a2, a3, a4);
    }

    /**
     * Weaves {@code Cipher.update(ByteBuffer, ByteBuffer)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code ByteBuffer} argument, passed through
     * @param a1 the call's {@code ByteBuffer} argument, passed through
     * @return what the cipher returned
     * @throws ShortBufferException as the cipher throws it
     */
    public static int update(Cipher receiver, ByteBuffer a0, ByteBuffer a1) throws ShortBufferException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.update(a0, a1);
    }

    /**
     * Weaves {@code Cipher.doFinal()}.
     *
     * @param receiver the cipher
     * @return what the cipher returned
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static byte[] doFinal(Cipher receiver) throws IllegalBlockSizeException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal();
    }

    /**
     * Weaves {@code Cipher.doFinal(byte[], int)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @return what the cipher returned
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws ShortBufferException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static int doFinal(Cipher receiver, byte[] a0, int a1) throws IllegalBlockSizeException, ShortBufferException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0, a1);
    }

    /**
     * Weaves {@code Cipher.doFinal(byte[])}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @return what the cipher returned
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static byte[] doFinal(Cipher receiver, byte[] a0) throws IllegalBlockSizeException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0);
    }

    /**
     * Weaves {@code Cipher.doFinal(byte[], int, int)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @return what the cipher returned
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static byte[] doFinal(Cipher receiver, byte[] a0, int a1, int a2) throws IllegalBlockSizeException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0, a1, a2);
    }

    /**
     * Weaves {@code Cipher.doFinal(byte[], int, int, byte[])}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @param a3 the call's {@code byte[]} argument, passed through
     * @return what the cipher returned
     * @throws ShortBufferException as the cipher throws it
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static int doFinal(Cipher receiver, byte[] a0, int a1, int a2, byte[] a3) throws ShortBufferException, IllegalBlockSizeException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0, a1, a2, a3);
    }

    /**
     * Weaves {@code Cipher.doFinal(byte[], int, int, byte[], int)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     * @param a3 the call's {@code byte[]} argument, passed through
     * @param a4 the call's {@code int} argument, passed through
     * @return what the cipher returned
     * @throws ShortBufferException as the cipher throws it
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static int doFinal(Cipher receiver, byte[] a0, int a1, int a2, byte[] a3, int a4) throws ShortBufferException, IllegalBlockSizeException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0, a1, a2, a3, a4);
    }

    /**
     * Weaves {@code Cipher.doFinal(ByteBuffer, ByteBuffer)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code ByteBuffer} argument, passed through
     * @param a1 the call's {@code ByteBuffer} argument, passed through
     * @return what the cipher returned
     * @throws ShortBufferException as the cipher throws it
     * @throws IllegalBlockSizeException as the cipher throws it
     * @throws BadPaddingException as the cipher throws it
     */
    public static int doFinal(Cipher receiver, ByteBuffer a0, ByteBuffer a1) throws ShortBufferException, IllegalBlockSizeException, BadPaddingException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.doFinal(a0, a1);
    }

    /**
     * Weaves {@code Cipher.updateAAD(byte[])}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     */
    public static void updateAAD(Cipher receiver, byte[] a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.updateAAD(a0);
    }

    /**
     * Weaves {@code Cipher.updateAAD(byte[], int, int)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code byte[]} argument, passed through
     * @param a1 the call's {@code int} argument, passed through
     * @param a2 the call's {@code int} argument, passed through
     */
    public static void updateAAD(Cipher receiver, byte[] a0, int a1, int a2) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.updateAAD(a0, a1, a2);
    }

    /**
     * Weaves {@code Cipher.updateAAD(ByteBuffer)}.
     *
     * @param receiver the cipher
     * @param a0 the call's {@code ByteBuffer} argument, passed through
     */
    public static void updateAAD(Cipher receiver, ByteBuffer a0) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.updateAAD(a0);
    }

    // --- Their init, reset, wrap and unwrap calls (#1324) ----------------------------------------
    //
    // Re-keying a shared primitive is as much a use of its one state as feeding it, and a Cipher
    // that only wraps or unwraps keys is used through nothing else. Like the hooks above, these
    // pass their arguments straight through and keep none: keys, certificates, parameters.

    /**
     * Weaves {@code Mac.init(Key)}.
     *
     * @param receiver the mac
     * @param key the call's {@code Key} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void init(Mac receiver, java.security.Key key) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(key);
    }

    /**
     * Weaves {@code Mac.init(Key, AlgorithmParameterSpec)}.
     *
     * @param receiver the mac
     * @param key the call's {@code Key} argument, passed through
     * @param params the call's {@code AlgorithmParameterSpec} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @throws java.security.InvalidAlgorithmParameterException as the original call does
     * @since 1.14.4
     */
    public static void init(Mac receiver, java.security.Key key, java.security.spec.AlgorithmParameterSpec params) throws java.security.InvalidKeyException, java.security.InvalidAlgorithmParameterException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(key, params);
    }

    /**
     * Weaves {@code Mac.reset()}.
     *
     * @param receiver the mac
     * @since 1.14.4
     */
    public static void reset(Mac receiver) {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.reset();
    }

    /**
     * Weaves {@code Signature.initSign(PrivateKey)}.
     *
     * @param receiver the signature
     * @param privateKey the call's {@code PrivateKey} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void initSign(Signature receiver, java.security.PrivateKey privateKey) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.initSign(privateKey);
    }

    /**
     * Weaves {@code Signature.initSign(PrivateKey, SecureRandom)}.
     *
     * @param receiver the signature
     * @param privateKey the call's {@code PrivateKey} argument, passed through
     * @param random the call's {@code SecureRandom} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void initSign(Signature receiver, java.security.PrivateKey privateKey, java.security.SecureRandom random) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.initSign(privateKey, random);
    }

    /**
     * Weaves {@code Signature.initVerify(PublicKey)}.
     *
     * @param receiver the signature
     * @param publicKey the call's {@code PublicKey} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void initVerify(Signature receiver, java.security.PublicKey publicKey) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.initVerify(publicKey);
    }

    /**
     * Weaves {@code Signature.initVerify(Certificate)}.
     *
     * @param receiver the signature
     * @param certificate the call's {@code Certificate} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void initVerify(Signature receiver, java.security.cert.Certificate certificate) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.initVerify(certificate);
    }

    /**
     * Weaves {@code Cipher.init(int, Key)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param key the call's {@code Key} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.Key key) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, key);
    }

    /**
     * Weaves {@code Cipher.init(int, Key, SecureRandom)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param key the call's {@code Key} argument, passed through
     * @param random the call's {@code SecureRandom} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.Key key, java.security.SecureRandom random) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, key, random);
    }

    /**
     * Weaves {@code Cipher.init(int, Key, AlgorithmParameterSpec)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param key the call's {@code Key} argument, passed through
     * @param params the call's {@code AlgorithmParameterSpec} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @throws java.security.InvalidAlgorithmParameterException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.Key key, java.security.spec.AlgorithmParameterSpec params) throws java.security.InvalidKeyException, java.security.InvalidAlgorithmParameterException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, key, params);
    }

    /**
     * Weaves {@code Cipher.init(int, Key, AlgorithmParameterSpec, SecureRandom)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param key the call's {@code Key} argument, passed through
     * @param params the call's {@code AlgorithmParameterSpec} argument, passed through
     * @param random the call's {@code SecureRandom} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @throws java.security.InvalidAlgorithmParameterException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.Key key, java.security.spec.AlgorithmParameterSpec params, java.security.SecureRandom random) throws java.security.InvalidKeyException, java.security.InvalidAlgorithmParameterException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, key, params, random);
    }

    /**
     * Weaves {@code Cipher.init(int, Key, AlgorithmParameters)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param key the call's {@code Key} argument, passed through
     * @param params the call's {@code AlgorithmParameters} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @throws java.security.InvalidAlgorithmParameterException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.Key key, java.security.AlgorithmParameters params) throws java.security.InvalidKeyException, java.security.InvalidAlgorithmParameterException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, key, params);
    }

    /**
     * Weaves {@code Cipher.init(int, Key, AlgorithmParameters, SecureRandom)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param key the call's {@code Key} argument, passed through
     * @param params the call's {@code AlgorithmParameters} argument, passed through
     * @param random the call's {@code SecureRandom} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @throws java.security.InvalidAlgorithmParameterException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.Key key, java.security.AlgorithmParameters params, java.security.SecureRandom random) throws java.security.InvalidKeyException, java.security.InvalidAlgorithmParameterException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, key, params, random);
    }

    /**
     * Weaves {@code Cipher.init(int, Certificate)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param certificate the call's {@code Certificate} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.cert.Certificate certificate) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, certificate);
    }

    /**
     * Weaves {@code Cipher.init(int, Certificate, SecureRandom)}.
     *
     * @param receiver the cipher
     * @param opmode the call's {@code int} argument, passed through
     * @param certificate the call's {@code Certificate} argument, passed through
     * @param random the call's {@code SecureRandom} argument, passed through
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static void init(Cipher receiver, int opmode, java.security.cert.Certificate certificate, java.security.SecureRandom random) throws java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        receiver.init(opmode, certificate, random);
    }

    /**
     * Weaves {@code Cipher.wrap(Key)}.
     *
     * @param receiver the cipher
     * @param key the call's {@code Key} argument, passed through
     * @return what the original call returns
     * @throws IllegalBlockSizeException as the original call does
     * @throws java.security.InvalidKeyException as the original call does
     * @since 1.14.4
     */
    public static byte[] wrap(Cipher receiver, java.security.Key key) throws IllegalBlockSizeException, java.security.InvalidKeyException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.wrap(key);
    }

    /**
     * Weaves {@code Cipher.unwrap(byte[], String, int)}.
     *
     * @param receiver the cipher
     * @param wrappedKey the call's {@code byte[]} argument, passed through
     * @param wrappedKeyAlgorithm the call's {@code String} argument, passed through
     * @param wrappedKeyType the call's {@code int} argument, passed through
     * @return what the original call returns
     * @throws java.security.InvalidKeyException as the original call does
     * @throws java.security.NoSuchAlgorithmException as the original call does
     * @since 1.14.4
     */
    public static java.security.Key unwrap(Cipher receiver, byte[] wrappedKey, String wrappedKeyAlgorithm, int wrappedKeyType) throws java.security.InvalidKeyException, java.security.NoSuchAlgorithmException {
        ControlledSchedule.point();
        recordCrypto(receiver);
        return receiver.unwrap(wrappedKey, wrappedKeyAlgorithm, wrappedKeyType);
    }

    // --- SSLEngine (#2328) -----------------------------------------------------------------------
    //
    // Two threads may wrap and unwrap beside each other, but not wrap beside wrap, so the two are recorded apart. The
    // handshake and close calls are not woven: the engine takes its own lock in each, and nothing forbids them there.

    /**
     * Weaves {@code SSLEngine.wrap(ByteBuffer, ByteBuffer)}.
     *
     * @param receiver the engine
     * @param src what is to be sent, passed through
     * @param dst where the record goes, passed through
     * @return what the engine returned
     * @throws SSLException as the engine throws it
     * @since 1.18.0
     */
    public static SSLEngineResult wrap(SSLEngine receiver, ByteBuffer src, ByteBuffer dst) throws SSLException {
        ControlledSchedule.point();
        recordWrap(receiver);
        return receiver.wrap(src, dst);
    }

    /**
     * Weaves {@code SSLEngine.wrap(ByteBuffer[], ByteBuffer)}.
     *
     * @param receiver the engine
     * @param srcs what is to be sent, passed through
     * @param dst where the record goes, passed through
     * @return what the engine returned
     * @throws SSLException as the engine throws it
     * @since 1.18.0
     */
    public static SSLEngineResult wrap(SSLEngine receiver, ByteBuffer[] srcs, ByteBuffer dst) throws SSLException {
        ControlledSchedule.point();
        recordWrap(receiver);
        return receiver.wrap(srcs, dst);
    }

    /**
     * Weaves {@code SSLEngine.wrap(ByteBuffer[], int, int, ByteBuffer)}.
     *
     * @param receiver the engine
     * @param srcs what is to be sent, passed through
     * @param offset the first of them, passed through
     * @param length how many of them, passed through
     * @param dst where the record goes, passed through
     * @return what the engine returned
     * @throws SSLException as the engine throws it
     * @since 1.18.0
     */
    public static SSLEngineResult wrap(SSLEngine receiver, ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) throws SSLException {
        ControlledSchedule.point();
        recordWrap(receiver);
        return receiver.wrap(srcs, offset, length, dst);
    }

    /**
     * Weaves {@code SSLEngine.unwrap(ByteBuffer, ByteBuffer)}.
     *
     * @param receiver the engine
     * @param src the record that arrived, passed through
     * @param dst where the message goes, passed through
     * @return what the engine returned
     * @throws SSLException as the engine throws it
     * @since 1.18.0
     */
    public static SSLEngineResult unwrap(SSLEngine receiver, ByteBuffer src, ByteBuffer dst) throws SSLException {
        ControlledSchedule.point();
        recordUnwrap(receiver);
        return receiver.unwrap(src, dst);
    }

    /**
     * Weaves {@code SSLEngine.unwrap(ByteBuffer, ByteBuffer[])}.
     *
     * @param receiver the engine
     * @param src the record that arrived, passed through
     * @param dsts where the message goes, passed through
     * @return what the engine returned
     * @throws SSLException as the engine throws it
     * @since 1.18.0
     */
    public static SSLEngineResult unwrap(SSLEngine receiver, ByteBuffer src, ByteBuffer[] dsts) throws SSLException {
        ControlledSchedule.point();
        recordUnwrap(receiver);
        return receiver.unwrap(src, dsts);
    }

    /**
     * Weaves {@code SSLEngine.unwrap(ByteBuffer, ByteBuffer[], int, int)}.
     *
     * @param receiver the engine
     * @param src the record that arrived, passed through
     * @param dsts where the message goes, passed through
     * @param offset the first of them, passed through
     * @param length how many of them, passed through
     * @return what the engine returned
     * @throws SSLException as the engine throws it
     * @since 1.18.0
     */
    public static SSLEngineResult unwrap(SSLEngine receiver, ByteBuffer src, ByteBuffer[] dsts, int offset, int length) throws SSLException {
        ControlledSchedule.point();
        recordUnwrap(receiver);
        return receiver.unwrap(src, dsts, offset, length);
    }

    private static void recordWrap(SSLEngine receiver) {
        SharedSslEngineDetector detector = AsyncTestContext.currentSharedSslEngineDetector();
        if (detector != null) {
            detector.recordWrap(receiver, "SSLEngine", Thread.currentThread());
        }
    }

    private static void recordUnwrap(SSLEngine receiver) {
        SharedSslEngineDetector detector = AsyncTestContext.currentSharedSslEngineDetector();
        if (detector != null) {
            detector.recordUnwrap(receiver, "SSLEngine", Thread.currentThread());
        }
    }

    private static void recordCrypto(Object receiver) {
        SharedStatefulCryptoDetector detector = AsyncTestContext.currentSharedStatefulCryptoDetector();
        if (detector == null) {
            return;
        }
        // The detector reads the kind and the algorithm from the instance, once, so the label is
        // only the class a reader would look for.
        if (receiver instanceof Mac mac) {
            detector.recordAccess(mac, "Mac", Thread.currentThread());
        } else if (receiver instanceof Signature signature) {
            detector.recordAccess(signature, "Signature", Thread.currentThread());
        } else {
            detector.recordAccess((Cipher) receiver, "Cipher", Thread.currentThread());
        }
    }
}
