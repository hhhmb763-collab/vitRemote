package com.vvtool.vitremote

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory diagnostic log the user can view/copy from the app. Never log the PIN. */
object Diag {
    private const val MAX = 300
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(tag: String, msg: String) {
        val line = "${fmt.format(Date())} [$tag] $msg"
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
        android.util.Log.i("vitRemote", line)
    }

    fun logError(tag: String, msg: String, t: Throwable) {
        log(tag, "$msg: ${t.javaClass.simpleName}: ${t.message}")
        t.stackTrace.take(6).forEach { log(tag, "  at $it") }
    }

    @Synchronized
    fun dump(): String = if (lines.isEmpty()) "(暂无日志)" else lines.joinToString("\n")

    @Synchronized
    fun recent(n: Int): String =
        if (lines.isEmpty()) "(暂无日志)" else lines.takeLast(n).joinToString("\n")
}
