package com.example.kotlinfixture

import java.util.LinkedList

/**
 * Collections filled under this object's monitor and copied with Kotlin's own `toList()` and `toMap()` (#2375). Each
 * shape keeps its state in a class of its own, since a report names the collection by its class.
 */
class SharedListSnapshots {

    private val list = ArrayList<String>()
    private val map = HashMap<String, String>()
    private val guarded = LinkedList<String>()

    /** Broken: the snapshot is taken without the lock the writers hold. */
    fun addThenSnapshot(): Int {
        synchronized(this) { list.add("one") }
        return list.toList().size
    }

    /** Broken in the same way, with a map. */
    fun putThenSnapshot(): Int {
        synchronized(this) { map["k"] = "one" }
        return map.toMap().size
    }

    fun addThenSnapshotUnderTheLock(): Int {
        synchronized(this) { guarded.add("one") }
        return synchronized(this) { guarded.toList().size }
    }
}
