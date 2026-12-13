package com.tollwall.sdk

internal object TestFiles {
    fun read(path: String): String =
        TestFiles::class.java.classLoader!!.getResourceAsStream(path)!!.use { it.readBytes().toString(Charsets.UTF_8) }
}
