package com.vvtool.vitremote

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic log: in-memory ring buffer + persisted to the app-private files dir
 * (rotated at 512 KB) so logs from before a crash survive a restart.
 * Never log the PIN, typed text or clipboard content.
 */
object Diag {
    private const val MAX_LINES = 400
    private const val MAX_BYTES = 512 * 1024
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var file: File? = null
    private var lastErrorKey = ""
    private var lastErrorAt = 0L
    private var suppressed = 0

    private val tags = mapOf(
        "perm" to "权限", "app" to "权限", "service" to "服务", "server" to "服务",
        "client" to "连接", "capture" to "捕获", "encoder" to "编码",
        "control" to "控制", "error" to "错误",
    )

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        try {
            val f = File(ctx.applicationContext.filesDir, "diag.log")
            file = f
            if (f.isFile) {
                val tail = f.readLines().takeLast(MAX_LINES)
                lines.clear(); lines.addAll(tail)
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        val line = "${fmt.format(Date())} [${tags[tag] ?: tag}] $msg"
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        android.util.Log.i("vitRemote", line)
        try {
            file?.let { f ->
                if (f.length() > MAX_BYTES) {
                    val keep = f.readLines().takeLast(MAX_LINES / 2)
                    f.writeText(keep.joinToString("\n") + "\n")
                }
                f.appendText(line + "\n")
            }
        } catch (_: Throwable) {}
    }

    /** Full-ish stack, de-duplicated: the same exception within 10 s is counted, not re-printed. */
    @Synchronized
    fun logError(tag: String, msg: String, t: Throwable) {
        val key = "$tag|${t.javaClass.name}|${t.message}"
        val now = System.currentTimeMillis()
        if (key == lastErrorKey && now - lastErrorAt < 10_000) { suppressed++; return }
        if (suppressed > 0) log("error", "上一异常 10 秒内重复 $suppressed 次，已省略")
        suppressed = 0; lastErrorKey = key; lastErrorAt = now
        log(tag, "$msg: ${t.javaClass.simpleName}: ${t.message}")
        t.stackTrace.take(8).forEach { log(tag, "  at $it") }
    }

    @Synchronized
    fun dump(): String = if (lines.isEmpty()) "(暂无日志)" else lines.joinToString("\n")

    @Synchronized
    fun recent(n: Int): String =
        if (lines.isEmpty()) "(暂无日志)" else lines.takeLast(n).joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        try { file?.writeText("") } catch (_: Throwable) {}
    }

    fun filePath(): String = file?.absolutePath ?: "(未初始化)"
}
