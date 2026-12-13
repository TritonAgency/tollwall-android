package com.tollwall.sdk.internal

import com.tollwall.sdk.LogLevel

/** Leveled logging through a sink, so pure code never touches android.util.Log. */
internal class Log(
    private val level: LogLevel,
    private val sink: (level: LogLevel, message: String, error: Throwable?) -> Unit,
) {
    fun error(error: Throwable? = null, message: () -> String) = write(LogLevel.ERROR, error, message)
    fun warn(error: Throwable? = null, message: () -> String) = write(LogLevel.WARN, error, message)
    fun info(message: () -> String) = write(LogLevel.INFO, null, message)
    fun debug(message: () -> String) = write(LogLevel.DEBUG, null, message)

    private fun write(at: LogLevel, error: Throwable?, message: () -> String) {
        if (level == LogLevel.NONE || at.ordinal > level.ordinal) return
        try {
            sink(at, message(), error)
        } catch (e: Throwable) {
            // logging must never break the app
        }
    }

    companion object {
        val NONE = Log(LogLevel.NONE) { _, _, _ -> }

        /** `tw_pk_test_…jvs` style: the prefix and the last 4 characters only. */
        fun redactKey(key: String): String {
            val prefix = Regex("^tw_[a-z]{2}_[a-z]+_").find(key)?.value ?: ""
            return prefix + "…" + key.takeLast(4)
        }
    }
}
