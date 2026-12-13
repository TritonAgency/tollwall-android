package com.tollwall.sdk.internal

/**
 * Analytics events waiting to be sent. Bounded and persisted: when the device stays offline the
 * oldest events are dropped, by count ([maxSize]) and by age ([maxAgeMillis]).
 */
internal class EventQueue(
    private val store: KeyValueStore,
    private val clock: () -> Long,
    private val maxSize: Int = 200,
    private val maxAgeMillis: Long = 7L * 24 * 60 * 60 * 1000,
) {
    class Entry(val userId: String, val queuedAt: Long, val event: Map<String, Any?>)
    class Batch(val userId: String, val entries: List<Entry>)

    private val lock = Any()
    private var loaded = false
    private val entries = ArrayList<Entry>()

    fun add(userId: String, event: Map<String, Any?>) {
        synchronized(lock) {
            load()
            entries.add(Entry(userId, clock(), event))
            while (entries.size > maxSize) entries.removeAt(0)
            persist()
        }
    }

    fun size(): Int = synchronized(lock) {
        load()
        entries.size
    }

    /** The oldest events of one customer, at most [max] (the API takes 50 per call). */
    fun peek(max: Int = 50): Batch? = synchronized(lock) {
        load()
        val first = entries.firstOrNull() ?: return null
        Batch(first.userId, entries.takeWhile { it.userId == first.userId }.take(max))
    }

    fun remove(batch: Batch) {
        synchronized(lock) {
            load()
            val gone = batch.entries.toSet()
            entries.removeAll { it in gone }
            persist()
        }
    }

    /** Drops events that are too old to be worth sending. */
    fun prune() {
        synchronized(lock) {
            load()
            val cutoff = clock() - maxAgeMillis
            if (entries.removeAll { it.queuedAt < cutoff }) persist()
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val saved = JsonUtil.parseObject(store.read(FILE)) ?: return
        for (item in saved.list("events")) {
            @Suppress("UNCHECKED_CAST")
            val map = item as? Map<String, Any?> ?: continue
            val userId = map.string("user") ?: continue
            val event = map.obj("event") ?: continue
            entries.add(Entry(userId, (map["queued_at"] as? Double)?.toLong() ?: 0L, event))
        }
        while (entries.size > maxSize) entries.removeAt(0)
    }

    private fun persist() {
        val list = entries.map { mapOf("user" to it.userId, "queued_at" to it.queuedAt.toDouble(), "event" to it.event) }
        store.write(FILE, JsonUtil.stringify(mapOf("events" to list)))
    }

    private companion object {
        const val FILE = "events.json"
    }
}
