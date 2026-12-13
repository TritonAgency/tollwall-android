package com.tollwall.sdk.internal

import java.io.File

/** Small named text blobs. Implementations are thread-safe; calls may block on disk. */
internal interface KeyValueStore {
    fun read(name: String): String?
    fun write(name: String, value: String)
    fun remove(name: String)
}

internal class MemoryStore : KeyValueStore {
    private val values = HashMap<String, String>()
    override fun read(name: String): String? = synchronized(values) { values[name] }
    override fun write(name: String, value: String) { synchronized(values) { values[name] = value } }
    override fun remove(name: String) { synchronized(values) { values.remove(name) } }
}

/** One file per name under a directory that is resolved on first use (off the main thread). */
internal class FileStore(private val directory: () -> File) : KeyValueStore {
    private val lock = Any()
    private val dir: File by lazy { directory().apply { mkdirs() } }

    override fun read(name: String): String? = synchronized(lock) {
        try {
            val file = File(dir, name)
            if (file.isFile) file.readText(Charsets.UTF_8) else null
        } catch (e: Exception) {
            null
        }
    }

    override fun write(name: String, value: String) {
        synchronized(lock) {
            try {
                val tmp = File(dir, "$name.tmp")
                tmp.writeText(value, Charsets.UTF_8)
                val target = File(dir, name)
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) tmp.delete()
                }
            } catch (e: Exception) {
                // a failed cache write only costs a later refetch
            }
        }
    }

    override fun remove(name: String) {
        synchronized(lock) {
            try {
                File(dir, name).delete()
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}
