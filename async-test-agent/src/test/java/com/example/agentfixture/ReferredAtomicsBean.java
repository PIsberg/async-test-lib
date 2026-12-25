package com.example.agentfixture;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * One thread writes a plain field and says so in an atomic, another polls the atomic and then updates the field, and
 * one of the two reaches the atomic only through a method reference.
 */
public class ReferredAtomicsBean {

    /** The plain field both threads update. */
    public static final class Box {
        int value;
    }

    /** The call that is made through a method reference. */
    public enum Form {
        BOOLEAN_GET, BOOLEAN_GET_UNBOUND, INTEGER_GET, INTEGER_INCREMENT, TICKET_GET, LONG_GET, UPDATER_GET,
        REFERENCE_GET, REFERENCE_SET, ELEMENT_GET, MARKABLE_IS_MARKED, MARKABLE_GET_REFERENCE
    }

    /** A counter of the program's own; its {@code get} is {@code AtomicInteger}'s, which is final. */
    public static final class Ticket extends AtomicInteger {
        private static final long serialVersionUID = 1L;
    }

    private static final AtomicIntegerFieldUpdater<ReferredAtomicsBean> COUNT =
            AtomicIntegerFieldUpdater.newUpdater(ReferredAtomicsBean.class, "count");

    private final Box box = new Box();
    private final AtomicBoolean flag = new AtomicBoolean();
    private final AtomicInteger integer = new AtomicInteger();
    private final Ticket ticket = new Ticket();
    private final AtomicLong along = new AtomicLong();
    private final AtomicReference<Box> reference = new AtomicReference<>();
    private final AtomicReferenceArray<Box> references = new AtomicReferenceArray<>(2);
    private final AtomicMarkableReference<Box> marked = new AtomicMarkableReference<>(null, false);
    volatile int count;

    private Runnable sayer(Form form) {
        return switch (form) {
            case BOOLEAN_GET, BOOLEAN_GET_UNBOUND -> () -> flag.set(true);
            case INTEGER_GET -> () -> integer.set(1);
            case INTEGER_INCREMENT -> integer::incrementAndGet;
            case TICKET_GET -> () -> ticket.set(1);
            case LONG_GET -> () -> along.set(1);
            case UPDATER_GET -> () -> COUNT.set(this, 1);
            case REFERENCE_GET -> () -> reference.set(box);
            case REFERENCE_SET -> {
                Consumer<Box> set = reference::set;
                yield () -> set.accept(box);
            }
            case ELEMENT_GET -> () -> references.set(1, box);
            case MARKABLE_IS_MARKED, MARKABLE_GET_REFERENCE -> () -> marked.set(box, true);
        };
    }

    private BooleanSupplier poll(Form form) {
        return switch (form) {
            case BOOLEAN_GET -> flag::get;
            case BOOLEAN_GET_UNBOUND -> {
                Predicate<AtomicBoolean> get = AtomicBoolean::get;
                yield () -> get.test(flag);
            }
            case INTEGER_GET -> {
                IntSupplier get = integer::get;
                yield () -> get.getAsInt() == 1;
            }
            case INTEGER_INCREMENT -> () -> integer.get() == 1;
            case TICKET_GET -> {
                IntSupplier get = ticket::get;
                yield () -> get.getAsInt() == 1;
            }
            case LONG_GET -> {
                LongSupplier get = along::get;
                yield () -> get.getAsLong() == 1;
            }
            case UPDATER_GET -> {
                ToIntFunction<ReferredAtomicsBean> get = COUNT::get;
                yield () -> get.applyAsInt(this) == 1;
            }
            case REFERENCE_GET -> {
                Supplier<Box> get = reference::get;
                yield () -> get.get() != null;
            }
            case REFERENCE_SET -> () -> reference.get() != null;
            case ELEMENT_GET -> {
                IntFunction<Box> get = references::get;
                yield () -> get.apply(1) != null;
            }
            case MARKABLE_IS_MARKED -> marked::isMarked;
            case MARKABLE_GET_REFERENCE -> {
                Supplier<Box> get = marked::getReference;
                yield () -> get.get() != null;
            }
        };
    }

    /** The other thread writes and then says so; this one updates the field once its poll says yes. */
    public int updateOncePolled(Form form) throws InterruptedException {
        Runnable say = sayer(form);
        Thread writer = new Thread(() -> {
            box.value = 1;
            say.run();
        }, "referred-writer");
        writer.start();
        BooleanSupplier said = poll(form);
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!said.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return 0;
            }
            Thread.sleep(1);
        }
        box.value++;
        return box.value;
    }

    /** The write comes after the store that the poll reads, so nothing orders the two updates. */
    public int updateWhatWasSaidTooEarly(Form form, Runnable untilWritten, Runnable written) {
        Runnable say = sayer(form);
        Thread writer = new Thread(() -> {
            say.run();
            box.value = 1;
            written.run();
        }, "referred-early-writer");
        writer.start();
        untilWritten.run();
        if (!poll(form).getAsBoolean()) {
            return 0;
        }
        box.value++;
        return box.value;
    }

    /** A supplier that can be written to a stream. */
    private interface SerializableSupplier extends IntSupplier, Serializable {
    }

    /** {@return what a serializable method reference to a counter answers after a round trip through a stream} */
    public static int serializedReference() throws IOException, ClassNotFoundException {
        AtomicInteger counter = new AtomicInteger(41);
        SerializableSupplier next = counter::incrementAndGet;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(next);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return ((SerializableSupplier) in.readObject()).getAsInt();
        }
    }
}
