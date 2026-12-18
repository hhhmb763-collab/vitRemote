package com.vvtool.vitremote

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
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
    private val inputExec = Executors.newSingleThreadExecutor { r -> Thread(r, "vit-root").apply { isDaemon = true } }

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

    // ---- Input channel: validated numbers/enums only, queued on one thread ----

    private fun queue(cmd: String) {
        inputExec.execute {
            val (code, out) = exec(cmd, 5000)
            if (code != 0) Diag.log("控制", "root 输入失败 code=$code $out cmd=${cmd.substringBefore(' ')}")
        }
    }

    fun tap(x: Int, y: Int) = queue("input tap ${x.coerceIn(0, 10000)} ${y.coerceIn(0, 10000)}")
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) =
        queue("input swipe ${x1.coerceIn(0, 10000)} ${y1.coerceIn(0, 10000)} ${x2.coerceIn(0, 10000)} ${y2.coerceIn(0, 10000)} ${ms.coerceIn(1, 5000)}")
    fun key(code: Int) = queue("input keyevent $code")

    /** ASCII-only text via `input text`; returns false for anything else (caller falls back). */
    fun textAscii(s: String): Boolean {
        if (s.isEmpty() || s.length > 200) return false
        if (!s.all { it.code in 32..126 && it !in "\"'`$\\;|&<>(){}[]!#*?~" }) return false
        queue("input text " + s.replace(" ", "%s"))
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
