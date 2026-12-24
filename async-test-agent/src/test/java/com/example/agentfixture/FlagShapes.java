package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/** Ways to look at a boolean field and to store it; read as bytecode, never run (#2270). */
@SuppressWarnings("all")
public class FlagShapes {

    static class Lent {
        boolean out;
    }

    static class Item {
        boolean inUse;
        boolean free = true;
        boolean verbose;
    }

    Thread owner;
    Thread next;
    int holds;
    boolean busy;
    boolean closed;
    int warnings;
    int head;
    static int sharedHead;
    Item slot = new Item();
    Item[] slots = {new Item()};
    final List<Item> items = new ArrayList<>();
    final ReentrantLock lock = new ReentrantLock();
    final Condition freed = lock.newCondition();

    void helper() { }

    // Each store below takes the flag.

    synchronized boolean takesAfterReturn() {
        if (busy) {
            return false;
        }
        busy = true;
        return true;
    }

    synchronized void takesAfterWaiting() throws InterruptedException {
        while (busy) {
            wait();
        }
        busy = true;
    }

    void takesAfterAwait() throws InterruptedException {
        lock.lock();
        try {
            while (busy) {
                freed.await();
            }
            busy = true;
        } finally {
            lock.unlock();
        }
    }

    synchronized boolean takesWithTwoReasonsNotTo() {
        if (busy || closed) {
            return false;
        }
        busy = true;
        return true;
    }

    synchronized boolean takesThroughALocal() {
        boolean taken = busy;
        if (taken) {
            return false;
        }
        busy = true;
        return true;
    }

    synchronized Item takesFromAList() throws InterruptedException {
        while (true) {
            for (Item item : items) {
                if (!item.inUse) {
                    item.inUse = true;
                    return item;
                }
            }
            wait();
        }
    }

    synchronized int takesFromAnArray() {
        for (int i = 0; i < slots.length; i++) {
            if (!slots[i].inUse) {
                slots[i].inUse = true;
                return i;
            }
        }
        return -1;
    }

    synchronized boolean takesTheItemInAField() {
        if (slot.inUse) {
            return false;
        }
        slot.inUse = true;
        return true;
    }

    synchronized Item takesANewOne() {
        for (Item item : items) {
            if (item.free) {
                item.free = false;
                return item;
            }
        }
        Item added = new Item();
        added.free = false;
        items.add(added);
        return added;
    }

    synchronized boolean takesWithACounterInBetween() {
        if (busy) {
            return false;
        }
        warnings++;
        busy = true;
        return true;
    }

    synchronized Item takesAtTheHead() {
        if (slots[head].inUse) {
            return null;
        }
        slots[head].inUse = true;
        return slots[head];
    }

    synchronized Lent takesANewOneToLend() {
        Lent added = new Lent();
        added.out = true;
        return added;
    }

    synchronized Lent takesOneToLend(Lent lent) {
        if (lent.out) {
            return null;
        }
        lent.out = true;
        return lent;
    }

    /** Not when it runs, as that changes nothing: the woven code compares the two. */
    synchronized Lent takesANewOneIfThatChangesIt() {
        Lent added = new Lent();
        added.out = false;
        return added;
    }

    synchronized void takesNothingButChecksWhatComesBack(Lent lent) {
        if (!lent.out) {
            throw new IllegalStateException();
        }
        lent.out = false;
    }

    // A thread kept as the owner is a flag too (#2273).

    synchronized boolean takesAsOwner() {
        if (owner != null) {
            return false;
        }
        owner = Thread.currentThread();
        return true;
    }

    synchronized void takesAsOwnerAfterWaiting() throws InterruptedException {
        Thread me = Thread.currentThread();
        while (owner != null) {
            wait();
        }
        owner = me;
    }

    synchronized void takesAsOwnerAgain() throws InterruptedException {
        while (owner != null && owner != Thread.currentThread()) {
            wait();
        }
        owner = Thread.currentThread();
        holds++;
    }

    synchronized void takesAsOwnerOnceItIsNot() throws InterruptedException {
        Thread me = Thread.currentThread();
        if (me == owner) {
            holds++;
            return;
        }
        while (owner != null) {
            wait();
        }
        owner = me;
        holds = 1;
    }

    // None of these does.

    synchronized void notWhenItGivesUpOwning() {
        if (owner != Thread.currentThread()) {
            throw new IllegalMonitorStateException();
        }
        owner = null;
    }

    synchronized void notForAnotherThread(Thread other) {
        if (owner == null) {
            owner = other;
        }
    }

    synchronized void notWhenAnotherOwnsIt() {
        if (owner != Thread.currentThread()) {
            owner = Thread.currentThread();
        }
    }

    synchronized void notWhenItOnlyKnowsItIsAnother() {
        Thread me = Thread.currentThread();
        if (owner == me) {
            holds++;
            return;
        }
        owner = me;
        holds = 1;
    }

    synchronized void notWhenAnotherOwnedItAndItSaysSo() {
        Thread me = Thread.currentThread();
        if (owner != null) {
            if (owner == me) {
                holds++;
                return;
            }
            warnings++;
        }
        owner = me;
    }

    synchronized void notAsOwnerWithoutALook() {
        owner = Thread.currentThread();
    }

    synchronized void notAsOwnerWhenTheLookChangesNothing() {
        if (owner != null) {
            warnings++;
        }
        owner = Thread.currentThread();
    }

    synchronized void notAsOwnerAfterWaitingOnce() throws InterruptedException {
        if (owner != null) {
            wait();
        }
        owner = Thread.currentThread();
    }

    synchronized void notAsTheOtherOwner() {
        if (next == null) {
            owner = Thread.currentThread();
        }
    }

    synchronized void notAsOwnerAfterAnotherStore(Thread other) {
        if (owner != null) {
            return;
        }
        owner = other;
        owner = Thread.currentThread();
    }

    synchronized Item notTheOneAfterTheHead() {
        if (slots[head].inUse) {
            return null;
        }
        head = (head + 1) % slots.length;
        slots[head].inUse = true;
        return slots[head];
    }

    synchronized Item notTheOneAfterTheSharedHead() {
        if (slots[sharedHead].inUse) {
            return null;
        }
        sharedHead++;
        slots[sharedHead].inUse = true;
        return slots[sharedHead];
    }

    synchronized Item notTheOneThatMayBeAfterTheHead(boolean next) {
        if (slots[head].inUse) {
            return null;
        }
        if (next) {
            head++;
        }
        slots[head].inUse = true;
        return slots[head];
    }

    synchronized void notAfterACallback(List<Runnable> callbacks) {
        if (busy) {
            return;
        }
        callbacks.forEach(Runnable::run);
        busy = true;
    }

    synchronized void notAfterACompletion(CompletableFuture<String> future) {
        if (busy) {
            return;
        }
        future.complete("done");
        busy = true;
    }

    synchronized void notAfterATask(FutureTask<String> task) {
        if (busy) {
            return;
        }
        task.run();
        busy = true;
    }

    synchronized void notAfterAStream(Stream<String> lazy) {
        if (busy) {
            return;
        }
        lazy.toList();
        busy = true;
    }

    synchronized void notAfterACompute(Map<String, String> map) {
        if (busy) {
            return;
        }
        map.computeIfAbsent("key", key -> {
            helper();
            return key;
        });
        busy = true;
    }

    synchronized void notWithoutALook() {
        busy = true;
    }

    synchronized void notWhenTheLookChangesNothing() {
        if (busy) {
            warnings++;
        }
        busy = true;
    }

    synchronized void notAfterWaitingOnce() throws InterruptedException {
        if (busy) {
            wait();
        }
        busy = true;
    }

    synchronized void notWhenItGivesUpWaiting() throws InterruptedException {
        for (int i = 0; i < 3 && busy; i++) {
            wait(10);
        }
        busy = true;
    }

    synchronized boolean notAfterACallThatMayLock() {
        if (busy) {
            return false;
        }
        helper();
        busy = true;
        return true;
    }

    boolean notInAnotherBlock() {
        synchronized (this) {
            if (busy) {
                return false;
            }
        }
        synchronized (this) {
            busy = true;
        }
        return true;
    }

    synchronized boolean notWhatItLookedAt(Item one, Item other) {
        if (one.inUse) {
            return false;
        }
        other.inUse = true;
        return true;
    }

    synchronized boolean notTheItemThatTookItsPlace(Item other) {
        Item before = slot;
        slot = other;
        if (before.inUse) {
            return false;
        }
        slot.inUse = true;
        return true;
    }

    synchronized boolean notTheItemOfTheLastRound() {
        Item last = null;
        for (Item item : items) {
            if (last != null && !last.inUse) {
                item.inUse = true;
                return true;
            }
            last = item;
        }
        return false;
    }

    synchronized boolean notTheOtherFlag() {
        if (closed) {
            return false;
        }
        busy = true;
        return true;
    }

    synchronized void notInTheNextRound() throws InterruptedException {
        if (busy) {
            return;
        }
        for (int i = 0; i < 2; i++) {
            busy = true;
            helper();
            busy = false;
            wait(1);
        }
    }

    synchronized void notAComputedValue(boolean value) {
        if (busy) {
            return;
        }
        busy = value;
    }

    synchronized Item notASettingOfANewOne() {
        Item added = new Item();
        added.verbose = true;
        items.add(added);
        return added;
    }

    synchronized void notAfterAnInterruptedWait() {
        if (busy) {
            return;
        }
        try {
            wait();
            return;
        } catch (InterruptedException e) {
            warnings++;
        }
        busy = true;
    }

    synchronized void notAfterAStoreOfAnything(boolean value) {
        if (busy) {
            return;
        }
        busy = value;
        busy = true;
    }

    synchronized void notWhatItSawBeforeWaiting() throws InterruptedException {
        boolean was = busy;
        wait();
        if (was) {
            return;
        }
        busy = true;
    }

    synchronized boolean notTheItemOfTheRoundBefore() {
        Item item = null;
        for (int i = 0; i < slots.length; i++) {
            if (item != null && item.inUse) {
                return false;
            }
            item = slots[i];
        }
        item.inUse = true;
        return true;
    }

    synchronized boolean notTheNextNewOne() {
        Item item = new Item();
        for (int i = 0; i < 2; i++) {
            if (item.inUse) {
                return false;
            }
            item = new Item();
            helper();
        }
        item.inUse = true;
        return true;
    }

    synchronized void notWhatItSawBeforeAStore(boolean value) {
        boolean was = busy;
        busy = value;
        if (was) {
            return;
        }
        busy = true;
    }

    synchronized void notWhatItMayHaveSeenBeforeWaiting(boolean wait) throws InterruptedException {
        boolean was = busy;
        if (wait) {
            wait();
        }
        if (was) {
            return;
        }
        busy = true;
    }

    synchronized void notAnItemThatMayHaveBeenReplaced(boolean replace, Item other) {
        if (slot.inUse) {
            return;
        }
        if (replace) {
            slot = other;
        }
        slot.inUse = true;
    }

    synchronized void notAnItemThatMayHaveBeenKept(boolean keep, Item other) {
        if (slot.inUse) {
            return;
        }
        if (keep) {
            warnings++;
        } else {
            slot = other;
        }
        slot.inUse = true;
    }

    synchronized void notAnItemThatMayHaveBeenReplacedAgain(boolean replace, Item first, Item other) {
        slot = first;
        if (slot.inUse) {
            return;
        }
        if (replace) {
            slot = other;
        }
        slot.inUse = true;
    }

    synchronized Item notANewOneAfterACall() {
        Item added = new Item();
        items.add(added);
        helper();
        added.free = false;
        return added;
    }

    synchronized Item notANewOneAfterACallThereMayBe(boolean call) {
        Item added = new Item();
        items.add(added);
        if (call) {
            helper();
        }
        added.free = false;
        return added;
    }

    synchronized boolean notWhatIsSetAlready() {
        if (!busy) {
            return false;
        }
        busy = true;
        return true;
    }
}
