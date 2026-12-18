package com.vvtool.vitremote

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app update check against the public GitHub Releases API (no token).
 * Network failures are reported to the caller / logged and never affect
 * screen streaming or control. Only the version is logged, never URLs.
 */
object Updater {

    private const val API_URL =
        "https://api.github.com/repos/hhhmb763-collab/vitRemote/releases/latest"
    private const val THROTTLE_MS = 6L * 60 * 60 * 1000

    data class Info(
        val latestVersion: String,
        val body: String,
        val apkUrl: String,
        val apkSize: Long,
        val digest: String?, // "sha256:..." from the release asset, may be absent
        val hasUpdate: Boolean,
        val checkedAt: Long,
    )

    @Volatile var last: Info? = null
        private set
    @Volatile private var checking = false

    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    /** Semantic-version compare: is [candidate] strictly newer than [current]? */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").substringBefore('-')
            .split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(candidate); val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * Async check on a background thread; [cb] is invoked on that thread with
     * (info, null) or (null, Chinese error). Non-forced checks are throttled
     * to once per 6 hours (a cached result is handed back instead).
     */
    fun checkAsync(ctx: Context, force: Boolean, cb: ((Info?, String?) -> Unit)? = null) {
        val app = ctx.applicationContext
        val prefs = Prefs(app)
        val now = System.currentTimeMillis()
        if (!force && last != null && now - prefs.lastUpdateCheck < THROTTLE_MS) {
            cb?.invoke(last, null); return
        }
        if (checking) { cb?.invoke(last, if (last == null) "正在检查更新" else null); return }
        checking = true
        Thread({
            try {
                val info = fetch(app)
                last = info
                prefs.lastUpdateCheck = System.currentTimeMillis()
                prefs.lastKnownLatest = info.latestVersion
                Diag.log("服务", "检查更新完成 最新版=v${info.latestVersion} 当前=v${currentVersion(app)} 有新版=${info.hasUpdate}")
                cb?.invoke(info, null)
            } catch (e: Exception) {
                prefs.lastUpdateCheck = System.currentTimeMillis()
                Diag.log("服务", "检查更新失败（不影响投屏控制）：${e.javaClass.simpleName}")
                cb?.invoke(null, "网络请求失败，请检查网络后重试")
            } finally {
                checking = false
            }
        }, "vit-update").apply { isDaemon = true }.start()
    }

    private fun fetch(ctx: Context): Info {
        val conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("User-Agent", "vitRemote/${currentVersion(ctx)}")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw IllegalStateException("HTTP $code")
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(text)
            val tag = json.optString("tag_name").removePrefix("v")
            val body = json.optString("body")
            var apkUrl = ""; var apkSize = 0L; var digest: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name").endsWith(".apk", true)) {
                        apkUrl = a.optString("browser_download_url")
                        apkSize = a.optLong("size")
                        digest = a.optString("digest").takeIf { it.isNotBlank() }
                        break
                    }
                }
            }
            if (tag.isBlank()) throw IllegalStateException("no tag")
            return Info(
                latestVersion = tag,
                body = body,
                apkUrl = apkUrl,
                apkSize = apkSize,
                digest = digest,
                hasUpdate = isNewer(tag, currentVersion(ctx)),
                checkedAt = System.currentTimeMillis(),
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Download the APK into cacheDir/update/, verifying size and (when the
     * release provides it) SHA-256 before handing the file back. Progress is
     * reported as (downloaded, total); set [cancel] to abort. [cb] runs on the
     * download thread with (file, null) or (null, Chinese error).
     */
    fun download(
        ctx: Context,
        info: Info,
        cancel: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
        cb: (File?, String?) -> Unit,
    ) {
        val app = ctx.applicationContext
        Thread({ downloadBlocking(app, info, cancel, onProgress, cb) },
            "vit-download").apply { isDaemon = true }.start()
    }

    private fun downloadBlocking(
        app: Context,
        info: Info,
        cancel: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
        cb: (File?, String?) -> Unit,
    ) {
            var file: File? = null
            try {
                if (info.apkUrl.isBlank()) { cb(null, "该版本没有可下载的安装包"); return }
                val dir = File(app.cacheDir, "update").apply { mkdirs() }
                val safeVer = info.latestVersion.filter { it.isDigit() || it == '.' }
                val target = File(dir, "vitRemote-$safeVer.apk")
                file = target
                val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "vitRemote/${currentVersion(app)}")
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode != 200) {
                        cb(null, "下载失败（服务器返回 ${conn.responseCode}），请重试"); return
                    }
                    val total = if (info.apkSize > 0) info.apkSize else conn.contentLengthLong
                    val md = MessageDigest.getInstance("SHA-256")
                    var done = 0L
                    var lastReport = 0L
                    conn.inputStream.use { input ->
                        target.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancel.get()) { target.delete(); cb(null, "已取消下载"); return }
                                val r = input.read(buf)
                                if (r < 0) break
                                out.write(buf, 0, r)
                                md.update(buf, 0, r)
                                done += r
                                val now = System.currentTimeMillis()
                                if (now - lastReport > 200) { lastReport = now; onProgress(done, total) }
                            }
                        }
                    }
                    onProgress(done, total)
                    if (info.apkSize > 0 && done != info.apkSize) {
                        target.delete()
                        Diag.log("服务", "更新包大小校验失败 期望=${info.apkSize} 实际=$done")
                        cb(null, "安装包大小校验不一致，已删除，请重新下载"); return
                    }
                    val expected = info.digest?.removePrefix("sha256:")?.lowercase()
                    if (!expected.isNullOrBlank()) {
                        val actual = md.digest().joinToString("") { "%02x".format(it) }
                        if (actual != expected) {
                            target.delete()
                            Diag.log("服务", "更新包 SHA-256 校验失败")
                            cb(null, "安装包 SHA-256 校验不一致，已删除，请重新下载"); return
                        }
                    }
                    Diag.log("服务", "更新包下载并校验完成 版本=v${info.latestVersion} 大小=$done")
                    cb(target, null)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                try { file?.delete() } catch (_: Exception) {}
                Diag.log("服务", "下载更新失败：${e.javaClass.simpleName}")
                cb(null, if (cancel.get()) "已取消下载" else "下载失败，请检查网络后重试")
            }
    }
}
