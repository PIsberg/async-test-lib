package se.deversity.asynctest.telemetry;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Leaves out a thread's read of a field when it is the same in every recorded respect as one the
 * thread just published, and no other access of that object came in between (#1729).
 *
 * <p>{@code AtomicityValidator} drops such a read when it arrives, but by then it has been through
 * the ring, and the one drain thread is slower than a loop that reads fields: BCrypt hashes ran
 * 100 to 400 times slower under {@code fields=true} and timed out as if deadlocked.
 *
 * <p>One instance per thread. What a thread knows about an object ends when its slot in
 * {@link #TOUCHED} changes, which any other thread's access of the object does, and so does the
 * thread's own write; it ends for every object when {@link #forgetAll} is called, as each event
 * that is not a field access does. Slots are shared by objects whose hashes meet, which can only
 * publish a read that could have been left out.
 */
final class RepeatedReads {

    private static final int SLOTS = 1 << 12;

    /** Per group of objects, the token of the thread that accessed one last; 0 for nobody. */
    private static final AtomicLongArray TOUCHED = new AtomicLongArray(SLOTS);

    /** Grows with every event after which a read may mean something else. */
    private static final AtomicLong CHANGES = new AtomicLong();

    /** The token of a read that is not in the ring yet. No slot ever holds it, not even for nobody. */
    private static final long UNKNOWN = -1L;

    private static final AtomicLong THREADS = new AtomicLong();

    private static final ThreadLocal<RepeatedReads> MINE = ThreadLocal.withInitial(RepeatedReads::new);

    /** How many reads one thread remembers; a loop rarely reads more fields than this. */
    private static final int REMEMBERED = 16;

    /** The upper half of every token of this thread; a token is never reused. */
    private final long thread = THREADS.incrementAndGet() << Integer.SIZE;

    private int tokens;

    /** Reads left out in all threads, in steps of {@link #COUNTED}. */
    private static final LongAdder LEFT_OUT = new LongAdder();

    private static final int COUNTED = 1 << 12;

    private int leftOut;

    private final @Nullable Read[] reads = new @Nullable Read[REMEMBERED];

    /** The access {@link #starts} let through, until {@link #published}. */
    private int slot;
    private long token;
    private @Nullable Read pending;

    /** What this thread asks at every access, kept so that {@link #MINE} is the one lookup of the thread (#1798). */
    private HappensBefore.@Nullable OfThread clock;
    private HeldLocks.@Nullable OfThread held;

    /** One published read. */
    private static final class Read {
        private int identity;
        private String field = "";
        private boolean volatileField;
        private int constantTag;
        private boolean afterVolatileRead;
        private long locks;
        private int ownMonitor;
        private int methodMonitor;
        private HappensBefore.@Nullable Stamp stamp;
        private long round;
        private long token;
        private long changes;
    }

    /** {@return the calling thread's instance} */
    static RepeatedReads mine() {
        return MINE.get();
    }

    /** {@return the calling thread's clock now, as {@link HappensBefore#current} answers it} */
    HappensBefore.Stamp stamp() {
        HappensBefore.OfThread mine = clock;
        if (mine == null) {
            mine = HappensBefore.ofThread();
            clock = mine;
        }
        return mine.stamp();
    }

    /** {@return the locks the calling thread holds now, which a cleared set must not answer for} */
    HeldLocks.OfThread held() {
        HeldLocks.OfThread mine = held;
        if (mine == null || mine.cleared()) {
            mine = HeldLocks.ofThread();
            held = mine;
        }
        return mine;
    }

    /** {@return how many reads were left out in this JVM, a little short} */
    static long leftOut() {
        return LEFT_OUT.sum();
    }

    /** Makes every thread publish its next read of everything. Called after the event it is for. */
    static void forgetAll() {
        CHANGES.incrementAndGet();
    }

    /**
     * {@return whether the access has to be published} If so, {@link #published} follows once it has been.
     *
     * @param identity          identity hash of the owner, not 0
     * @param field             field identifier
     * @param isWrite           true for a write
     * @param volatileField     whether the field is declared {@code volatile}
     * @param constantTag       the constant stored
     * @param afterVolatileRead whether a volatile field of the owner was read first
     * @param locks             the locks held
     * @param ownMonitor        identity hash of the owner when its monitor is held, else 0
     * @param methodMonitor     identity hash of the synchronized method's monitor, else 0
     * @param stamp             the thread's clock
     * @param round             the harness round
     */
    @SuppressWarnings("ReferenceEquality") // the clock object itself, as the detector compares it
    @SuppressFBWarnings(value = {"AT_NONATOMIC_64BIT_PRIMITIVE", "AT_STALE_THREAD_WRITE_OF_PRIMITIVE"},
            justification = "Each instance belongs to one thread, the one whose ThreadLocal holds it.")
    boolean starts(int identity, String field, boolean isWrite, boolean volatileField, int constantTag,
                   boolean afterVolatileRead, long locks, int ownMonitor, int methodMonitor,
                   HappensBefore.@Nullable Stamp stamp, long round) {
        int mixed = identity * 0x9E3779B9;
        slot = mixed >>> 20;
        // Read before the access is published, so a change that arrives meanwhile counts as later.
        long changes = CHANGES.get();
        long touched = TOUCHED.get(slot);
        int index = (mixed >>> 8 ^ field.hashCode()) & REMEMBERED - 1;
        Read known = isWrite ? null : reads[index];
        if (known != null && known.token == touched && known.changes == changes
                && known.identity == identity && known.field.equals(field)
                && known.stamp == stamp && known.round == round // NOPMD - the clock object itself
                && known.locks == locks && known.ownMonitor == ownMonitor && known.methodMonitor == methodMonitor
                && known.volatileField == volatileField && known.afterVolatileRead == afterVolatileRead
                && known.constantTag == constantTag) {
            leftOut++;
            if (leftOut == COUNTED) {
                LEFT_OUT.add(COUNTED);
                leftOut = 0;
            }
            return false;
        }
        boolean mineAlready = touched >>> Integer.SIZE == thread >>> Integer.SIZE;
        if (isWrite || !mineAlready) {
            tokens++;
            touched = thread | (tokens & 0xFFFFFFFFL);
            TOUCHED.set(slot, touched);
        }
        token = touched;
        pending = null;
        if (!isWrite) {
            Read read = known != null ? known : new Read();
            read.identity = identity;
            read.field = field;
            read.volatileField = volatileField;
            read.constantTag = constantTag;
            read.afterVolatileRead = afterVolatileRead;
            read.locks = locks;
            read.ownMonitor = ownMonitor;
            read.methodMonitor = methodMonitor;
            read.stamp = stamp;
            read.round = round;
            read.changes = changes;
            read.token = UNKNOWN;
            reads[index] = read;
            pending = read;
        }
        return true;
    }

    /**
     * Says that the access {@link #starts} let through is in the ring.
     *
     * <p>Another thread may have accessed the object meanwhile, and which of the two came first in
     * the ring is not known here, so then nobody knows anything about the object: both publish
     * their next read.
     */
    void published() {
        if (TOUCHED.get(slot) != token) {
            TOUCHED.set(slot, 0L);
        } else if (pending != null) {
            pending.token = token;
        }
    }
}
