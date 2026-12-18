package com.vvtool.vitremote

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * File uploads from the web page (strong-PIN mode only; enforced by WebServer).
 * Files land in Download/vitRemote via MediaStore on Android 10+, or the public
 * Download directory on older versions. The most recent upload is remembered
 * (across restarts) so the page can ask to open it: for an APK that launches
 * the system installer and the user confirms on the phone — never silent.
 */
object Uploads {

    const val MAX_BYTES = 200L * 1024 * 1024

    class UploadException(val code: Int, message: String) : Exception(message)

    data class Stored(val name: String, val size: Long, val apk: Boolean, val uri: Uri)

    @Volatile private var appCtx: Context? = null
    @Volatile var last: Stored? = null
        private set

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        if (last == null) {
            val sp = ctx.getSharedPreferences("upload", Context.MODE_PRIVATE)
            val uri = sp.getString("uri", null)
            val name = sp.getString("name", null)
            if (uri != null && name != null) {
                last = Stored(name, sp.getLong("size", 0), sp.getBoolean("apk", false), Uri.parse(uri))
            }
        }
    }

    /** Percent-decode an encodeURIComponent header value ('+' stays '+', unlike form encoding). */
    fun decodeName(raw: String?): String {
        if (raw.isNullOrBlank()) return "upload.bin"
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val v = raw.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) { bytes.write(v); i += 3; continue }
            }
            bytes.write(c.toString().toByteArray(Charsets.UTF_8)); i++
        }
        return sanitize(String(bytes.toByteArray(), Charsets.UTF_8))
    }

    /** Strip any path and characters that could escape the target folder. */
    fun sanitize(name: String): String {
        var n = name.substringAfterLast('/').substringAfterLast('\\')
        n = n.map { c -> if (c.code < 32 || c in "\\/:*?\"<>|") '_' else c }.joinToString("")
        n = n.trim().trim('.')
        if (n.isEmpty()) n = "upload.bin"
        if (n.length > 120) {
            val dot = n.lastIndexOf('.')
            val ext = if (dot > 0 && n.length - dot <= 10) n.substring(dot) else ""
            n = n.substring(0, 120 - ext.length) + ext
        }
        return n
    }

    private fun mimeOf(name: String): String {
        if (name.endsWith(".apk", true)) return "application/vnd.android.package-archive"
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    /**
     * Stream [input] to Download/vitRemote. [declared] is the Content-Length
     * (-1 if unknown); the real byte count is enforced while copying either way.
     */
    fun store(input: InputStream, rawName: String?, declared: Long): Stored {
        val ctx = appCtx ?: throw UploadException(500, "服务未就绪，请稍后再试")
        if (declared > MAX_BYTES) throw UploadException(413, "文件超过 200MB 上限")
        val name = decodeName(rawName)
        val stored = if (Build.VERSION.SDK_INT >= 29) storeMediaStore(ctx, input, name)
        else storeLegacy(ctx, input, name)
        last = stored
        ctx.getSharedPreferences("upload", Context.MODE_PRIVATE).edit()
            .putString("uri", stored.uri.toString())
            .putString("name", stored.name)
            .putLong("size", stored.size)
            .putBoolean("apk", stored.apk)
            .apply()
        Diag.log("连接", "文件上传完成 大小=${stored.size} apk=${stored.apk} 已保存到 Download/vitRemote")
        return stored
    }

    private fun copyCapped(input: InputStream, out: java.io.OutputStream): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            total += r
            if (total > MAX_BYTES) throw UploadException(413, "文件超过 200MB 上限")
            out.write(buf, 0, r)
        }
        out.flush()
        return total
    }

    private fun storeMediaStore(ctx: Context, input: InputStream, name: String): Stored {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeOf(name))
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/vitRemote")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw UploadException(500, "无法在 Download/vitRemote 创建文件")
        try {
            val size = resolver.openOutputStream(uri)?.use { copyCapped(input, it) }
                ?: throw UploadException(500, "无法写入文件")
            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            // MediaStore may have renamed on collision; report the real name
            var realName = name
            try {
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { realName = it }
                }
            } catch (_: Exception) {}
            return Stored(realName, size, realName.endsWith(".apk", true), uri)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun storeLegacy(ctx: Context, input: InputStream, name: String): Stored {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "vitRemote")
        if (!dir.isDirectory && !dir.mkdirs()) throw UploadException(500, "无法创建 Download/vitRemote 目录")
        var file = File(dir, name)
        var i = 1
        while (file.exists()) {
            val dot = name.lastIndexOf('.')
            file = if (dot > 0) File(dir, "${name.substring(0, dot)} ($i)${name.substring(dot)}")
            else File(dir, "$name ($i)")
            i++
        }
        try {
            val size = FileOutputStream(file).use { copyCapped(input, it) }
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            return Stored(file.name, size, file.name.endsWith(".apk", true), uri)
        } catch (e: Exception) {
            try { file.delete() } catch (_: Exception) {}
            throw e
        }
    }

    /** Launch the system installer for the most recently uploaded APK. */
    fun openLastApk(ctx: Context): Pair<Boolean, String> {
        val up = last ?: return false to "还没有上传过文件"
        if (!up.apk) return false to "最近上传的不是 APK 文件"
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(up.uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            Diag.log("控制", "已拉起系统安装器（最近上传的 APK）")
            true to "已拉起系统安装器，请在手机上确认安装"
        } catch (e: Exception) {
            Diag.logError("控制", "拉起系统安装器失败", e)
            false to "无法打开安装器：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
