package com.vvtool.vitremote

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Optional root enhancement. Only fixed command templates are ever executed;
 * every value coming from the web page is validated as a number/enum first,
 * so nothing from the network can become an arbitrary shell command.
 * The web page still requires the PIN and stays LAN-only.
 */
object RootShell {
    @Volatile var available = false
        private set
    private var proc: Process? = null
    private var stdin: BufferedWriter? = null
    private val outLines = LinkedBlockingQueue<String>()
    private val lock = Any()

    private fun ensure(): Boolean {
        if (proc?.isAlive == true) return true
        return try {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            proc = p
            stdin = BufferedWriter(OutputStreamWriter(p.outputStream))
            outLines.clear()
            Thread({
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).forEachLine { outLines.offer(it) }
                } catch (_: Throwable) {}
            }, "vit-root-out").apply { isDaemon = true }.start()
            true
        } catch (e: Throwable) {
            Diag.logError("权限", "启动 su 失败（可能无 root）", e)
            proc = null; stdin = null; available = false
            false
        }
    }

    /** Run one fixed command, return exit code to output. -1 on timeout/no root. */
    fun exec(cmd: String, timeoutMs: Long = 8000): Pair<Int, String> = synchronized(lock) {
        if (!ensure()) return -1 to "no su"
        val marker = "__VIT_DONE__"
        return try {
            stdin!!.write(cmd + "; echo " + marker + "$?\n"); stdin!!.flush()
            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val line = outLines.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (line.startsWith(marker)) {
                    return (line.removePrefix(marker).trim().toIntOrNull() ?: -1) to sb.toString().trim()
                }
                if (sb.length < 8000) sb.append(line).append('\n')
            }
            Diag.log("权限", "root 命令超时，已重置 su 会话")
            closeLocked()
            -1 to "timeout"
        } catch (e: Throwable) {
            Diag.logError("权限", "root 命令执行失败", e)
            closeLocked()
            -1 to (e.message ?: "error")
        }
    }

    fun check(): Boolean {
        val (code, out) = exec("id")
        available = code == 0 && out.contains("uid=0")
        Diag.log("权限", "root 检查 available=$available")
        return available
    }

    private fun closeLocked() {
        try { stdin?.write("exit\n"); stdin?.flush() } catch (_: Throwable) {}
        try { proc?.destroy() } catch (_: Throwable) {}
        proc = null; stdin = null; available = false
    }

    fun close() = synchronized(lock) { closeLocked() }

    /** One-tap grants. Every step is logged; failures are reported, never silent. */
    fun grantAll(ctx: Context): List<Pair<String, Boolean>> {
        val pkg = ctx.packageName
        require(pkg.matches(Regex("[A-Za-z0-9_.]+"))) { "bad package" }
        val results = ArrayList<Pair<String, Boolean>>()
        fun step(name: String, cmd: String) {
            val (code, out) = exec(cmd)
            val ok = code == 0
            Diag.log("权限", "root 一键授权 [$name] ${if (ok) "成功" else "失败 code=$code $out"}")
            results += name to ok
        }
        if (!check()) return listOf("root" to false)
        if (Build.VERSION.SDK_INT >= 37)
            step("本地网络权限", "pm grant $pkg android.permission.ACCESS_LOCAL_NETWORK")
        if (Build.VERSION.SDK_INT >= 33)
            step("通知权限", "pm grant $pkg android.permission.POST_NOTIFICATIONS")
        step("声音传输权限(RECORD_AUDIO)", "pm grant $pkg android.permission.RECORD_AUDIO")
        step("未知应用安装(更新用)", "appops set $pkg REQUEST_INSTALL_PACKAGES allow")
        step("免屏幕授权弹窗(PROJECT_MEDIA)", "appops set $pkg PROJECT_MEDIA allow")
        Diag.log("权限", "PROJECT_MEDIA 已设置：之后可能不再弹屏幕授权，复现断开问题时请注意区分")
        step("电池白名单", "dumpsys deviceidle whitelist +$pkg")
        // Enable our accessibility service without dropping the user's existing ones
        val me = ComponentName(ctx, RemoteService::class.java).flattenToString()
        val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val merged = (cur.split(':').filter { it.isNotBlank() } + me).distinct().joinToString(":")
        if (merged.matches(Regex("[A-Za-z0-9_./:]+"))) {
            step("自动启用无障碍", "settings put secure enabled_accessibility_services $merged")
            step("无障碍总开关", "settings put secure accessibility_enabled 1")
        } else {
            Diag.log("权限", "root 一键授权 [自动启用无障碍] 跳过：现有值含非法字符")
            results += "自动启用无障碍" to false
        }
        return results
    }

    // ---- Input channel: validated numbers/enums only ----
    // Synchronous: the caller (WebSocket thread) waits for the real result so the
    // ack it sends back is truthful. exec() serializes on [lock].

    private fun run(cmd: String, timeoutMs: Long = 5000): Boolean {
        val (code, out) = exec(cmd, timeoutMs)
        if (code != 0) Diag.log("控制", "root 输入失败 code=$code $out cmd=${cmd.substringBefore(' ')}")
        return code == 0
    }

    /**
     * Fire-and-forget: write the command to the resident su shell in the
     * background and return as soon as it is queued. `input` spawns a fresh
     * app_process per call (tens to hundreds of ms); waiting for it plus the
     * swipe duration before acking made game taps feel a beat late and
     * serialized every queued tap behind the previous one. The ack for
     * these honestly says "已发送". Output is discarded so no stale lines
     * pollute the marker protocol of synchronous exec().
     * NOT backgrounded with &: parallel input processes raced each other,
     * multi-card tap sequences interleaved and toggled selections off.
     * Queued in the resident shell they run strictly in order; the write
     * itself still returns immediately so ack stays fast.
     */
    fun execAsync(cmd: String): Boolean = synchronized(lock) {
        if (!ensure()) return false
        return try {
            stdin!!.write("($cmd) >/dev/null 2>&1\n"); stdin!!.flush()
            true
        } catch (e: Throwable) {
            Diag.logError("控制", "root 异步命令写入失败", e)
            closeLocked()
            false
        }
    }

    private fun swipeCmd(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) =
        "input swipe ${x1.coerceIn(0, 10000)} ${y1.coerceIn(0, 10000)} " +
            "${x2.coerceIn(0, 10000)} ${y2.coerceIn(0, 10000)} ${ms.coerceIn(1, 5000)}"

    /** One same-point swipe tap, dispatched without waiting for it to finish. */
    fun tapAsync(x: Int, y: Int, ms: Int): Boolean =
        execAsync(swipeCmd(x, y, x, y, ms))

    fun swipeAsync(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean =
        execAsync(swipeCmd(x1, y1, x2, y2, ms))

    /**
     * Many taps as ONE background shell sequence: order is preserved by the
     * shell, taps are spaced by [gapMs], and the caller acks immediately
     * instead of waiting for N `input` processes one by one.
     */
    fun tapManyAsync(points: List<Pair<Int, Int>>, ms: Int, gapMs: Int): Boolean {
        if (points.isEmpty() || points.size > 64) return false
        val gap = gapMs.coerceIn(0, 2000)
        val seq = points.joinToString("; ") { (x, y) ->
            swipeCmd(x, y, x, y, ms) +
                if (gap > 0) "; sleep ${gap / 1000}.${(gap % 1000).toString().padStart(3, '0')}" else ""
        }
        return execAsync(seq)
    }

    /**
     * Direct touch-node injection (Ace5: /dev/input/event6 touchpanel,
     * ABS_MT raw max 20224x44480 = pixel*16 on 1264x2780). Display pixel
     * coords are rotated back to physical portrait raw coords here.
     * Fixed template, validated numbers only. Async like swipeAsync.
     * Touch point is minimal-precise: pressure 40, touch major/minor 6 raw
     * units (=0.375px at raw=pixel*16). Hit testing uses the point only;
     * contact size never widens the target, this just keeps it fingertip-
     * small and consistent with the input/accessibility channels.
     */
    fun sendeventSwipeAsync(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int,
                            dispW: Int, dispH: Int, rotation: Int): Boolean {
        fun raw(x: Int, y: Int): Pair<Int, Int> {
            val (px, py) = when (rotation) {
                1 -> y to (dispW - x)          // landscape CW: dispW=2780,dispH=1264
                3 -> (dispH - y) to x          // landscape CCW
                2 -> (dispW - x) to (dispH - y)
                else -> x to y
            }
            return (px.coerceIn(0, 1263) * 16) to (py.coerceIn(0, 2779) * 16)
        }
        val (ax, ay) = raw(x1, y1); val (bx, by) = raw(x2, y2)
        val d = ms.coerceIn(1, 5000)
        val dev = "/dev/input/event6"
        fun ev(t: Int, c: Int, v: Int) = "sendevent $dev $t $c $v"
        val steps = 8
        val moves = (1..steps).joinToString("; ") { i ->
            val mx = ax + (bx - ax) * i / steps; val my = ay + (by - ay) * i / steps
            ev(3, 53, mx) + "; " + ev(3, 54, my) + "; " + ev(0, 0, 0)
        }
        val cmd = listOf(
            ev(3, 47, 0), ev(3, 57, 0), ev(1, 330, 1),
            ev(3, 53, ax), ev(3, 54, ay), ev(3, 58, 40), ev(3, 48, 6), ev(3, 49, 6), ev(0, 0, 0),
            "sleep ${d / 1000}.${(d % 1000).toString().padStart(3, '0')}",
            moves,
            ev(3, 57, -1), ev(1, 330, 0), ev(0, 0, 0)
        ).joinToString("; ")
        return execAsync(cmd)
    }

    fun tap(x: Int, y: Int): Boolean =
        run("input tap ${x.coerceIn(0, 10000)} ${y.coerceIn(0, 10000)}")

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean {
        val d = ms.coerceIn(1, 5000)
        return run(
            "input swipe ${x1.coerceIn(0, 10000)} ${y1.coerceIn(0, 10000)} " +
                "${x2.coerceIn(0, 10000)} ${y2.coerceIn(0, 10000)} $d",
            d + 5000L
        )
    }

    fun key(code: Int): Boolean = run("input keyevent ${code.coerceIn(0, 1000)}")

    fun keyLong(code: Int): Boolean =
        run("input keyevent --longpress ${code.coerceIn(0, 1000)}", 8000)

    /** Same key [n] times in as few commands as possible (e.g. backspace x n). */
    fun keyRepeat(code: Int, n: Int): Boolean {
        var left = n.coerceIn(1, 1000)
        val c = code.coerceIn(0, 1000)
        while (left > 0) {
            val chunk = minOf(left, 50)
            if (!run("input keyevent " + List(chunk) { c }.joinToString(" "), 10000)) return false
            left -= chunk
        }
        return true
    }

    /** Key combination such as Ctrl+A via `input keycombination` (validated codes only). */
    fun keyCombo(codes: List<Int>): Boolean {
        if (codes.isEmpty() || codes.size > 4) return false
        return run("input keycombination " + codes.joinToString(" ") { it.coerceIn(0, 1000).toString() }, 8000)
    }

    /**
     * All printable ASCII (plus newlines) via `input text`; returns false for
     * anything else so the caller can fall back to accessibility input.
     * Escaping, in order: `%` -> `%%` and space -> `%s` for `input text`
     * itself, then the whole argument is single-quoted for the shell with
     * `'` -> `'\''`. Unescaped text is never spliced into a command.
     * Newlines are split into separate lines joined by Enter keyevents.
     */
    fun textAscii(s: String): Boolean {
        if (s.isEmpty() || s.length > 20000) return false
        val norm = s.replace("\r\n", "\n").replace('\r', '\n')
        if (!norm.all { it == '\n' || it.code in 32..126 }) return false
        val lines = norm.split('\n')
        for ((i, line) in lines.withIndex()) {
            if (i > 0 && !key(66)) return false
            var off = 0
            while (off < line.length) {
                val chunk = line.substring(off, minOf(off + 200, line.length))
                off += chunk.length
                val arg = chunk.replace("%", "%%").replace(" ", "%s")
                    .replace("'", "'\\''")
                if (!run("input text '$arg'", 10000)) return false
            }
        }
        return true
    }

    /** Recent logcat lines about this app / crashes, for the exported diagnostic file. */
    fun logcatTail(pkg: String): String {
        if (!available) return "(root 未就绪，未读取 logcat)"
        val (_, out) = exec(
            "logcat -d -t 400 | grep -iE 'vitremote|AndroidRuntime|FATAL EXCEPTION' | tail -n 100", 15000
        )
        return out.ifBlank { "(无相关 logcat 行)" }
    }
}
