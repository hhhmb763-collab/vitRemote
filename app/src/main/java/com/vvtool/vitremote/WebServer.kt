package com.vvtool.vitremote

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * Minimal HTTP + WebSocket server (RFC 6455), no external libraries.
 * One thread per connection, blocking I/O => ~0% CPU while idle.
 */
class WebServer(
    private val port: Int,
    private val pin: String,
    private val strongPin: Boolean,
    indexHtml: ByteArray,
    private val listener: Listener,
) {
    interface Listener {
        fun onOpen(c: Client)
        fun onText(c: Client, msg: String)
        fun onClose(c: Client, reason: String)
    }

    // Gzip the page once at startup to save bandwidth
    private val indexGz: ByteArray = ByteArrayOutputStream().also { bo ->
        GZIPOutputStream(bo).use { it.write(indexHtml) }
    }.toByteArray()

    /** Authenticated clients only: unauthenticated sockets never reach this list,
     *  so they receive no video, device info or diagnostic log. */
    val clients = CopyOnWriteArrayList<Client>()
    private val pendingAuth = AtomicInteger(0)
    private val servers = ArrayList<ServerSocket>()

    companion object {
        private const val MAX_AUTHED_CLIENTS = 3
        private const val MAX_PENDING_AUTH = 8
        private const val AUTH_TIMEOUT_MS = 10_000
        private const val MAX_FAILURES = 5
        private const val BASE_LOCK_MS = 60_000L
        private const val MAX_LOCK_MS = 30 * 60_000L

        // Per-source failure/lock state. Static so restarting the server
        // (config change, PIN change) does not reset an attacker's lockout.
        private class FailState {
            var failures = 0
            var lockLevel = 0
            var lockedUntil = 0L
        }
        private val failStates = ConcurrentHashMap<String, FailState>()
    }

    /** http on [port]; https on port+1 (secure context => WebCodecs, lowest latency). */
    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port), 16)
        servers.add(ss); acceptLoop(ss)
        try {
            Tls.context?.serverSocketFactory?.createServerSocket()?.let { ts ->
                ts.reuseAddress = true
                ts.bind(InetSocketAddress(port + 1), 16)
                servers.add(ts); acceptLoop(ts)
            }
        } catch (_: Exception) {}
    }

    private fun acceptLoop(ss: ServerSocket) {
        Thread({
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                Thread({ handle(s) }, "vit-conn").apply { isDaemon = true }.start()
            }
        }, "vit-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        servers.forEach { try { it.close() } catch (_: Exception) {} }
        servers.clear()
        clients.forEach { it.close() }
        clients.clear()
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 15000
            val inp = s.getInputStream().buffered(8192)
            val out = s.getOutputStream()
            val reqLine = readLine(inp) ?: return s.close()
            val headers = HashMap<String, String>()
            while (true) {
                val l = readLine(inp) ?: return s.close()
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val method = reqLine.split(' ').getOrElse(0) { "GET" }
            val target = reqLine.split(' ').getOrElse(1) { "/" }
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val key = headers["sec-websocket-key"]
            // Source identity for rate limiting. Behind a Cloudflare tunnel every
            // socket arrives from 127.0.0.1, so prefer the tunnel's client-IP
            // headers when present; direct LAN connections use the socket IP.
            val source = headers["cf-connecting-ip"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: headers["x-forwarded-for"]?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }
                ?: s.inetAddress?.hostAddress ?: "?"

            if (path == "/upload") {
                handleUpload(s, inp, out, headers, method, source)
            } else if (path == "/ws" && key != null) {
                val accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    Base64.NO_WRAP
                )
                out.write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
                )
                out.flush()
                val c = Client(s, out, source)
                // Old cached pages put the PIN in the URL query; that is no longer
                // accepted (it leaks into tunnel/proxy logs and browser history).
                if (query.split('&').any { it.startsWith("k=") }) {
                    Diag.log("client", "旧版网页尝试用 URL 里的 PIN 连接，已拒绝 来源=$source")
                    c.send("{\"t\":\"err\",\"m\":\"网页版本已更新，请刷新页面后重新输入 PIN\"}")
                    return s.close()
                }
                if (pendingAuth.incrementAndGet() > MAX_PENDING_AUTH) {
                    pendingAuth.decrementAndGet()
                    Diag.log("client", "待认证连接过多，已拒绝 来源=$source")
                    c.send(authFailJson("连接过多，请稍后再试", 0))
                    return s.close()
                }
                // The PIN arrives as the first WebSocket message ("auth:<pin>"),
                // never in the URL. Until it checks out the socket gets nothing.
                s.soTimeout = AUTH_TIMEOUT_MS
                var reason = "连接结束"
                try {
                    reason = wsLoop(c, inp)
                } catch (e: Exception) {
                    reason = when (e) {
                        is java.net.SocketTimeoutException ->
                            if (c.authenticated) "心跳超时（60 秒无数据）" else "认证超时（10 秒内未通过 PIN 校验）"
                        is EOFException -> "对方关闭连接"
                        else -> "${e.javaClass.simpleName}: ${e.message}"
                    }
                } finally {
                    if (!c.authenticated) pendingAuth.decrementAndGet()
                    val wasAuthed = clients.remove(c)
                    c.close()
                    if (wasAuthed) listener.onClose(c, reason)
                    else Diag.log("client", "未认证连接结束 来源=$source 原因=$reason")
                }
            } else if (path == "/" || path == "/index.html") {
                val gz = headers["accept-encoding"]?.contains("gzip") == true
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                        (if (gz) "Content-Encoding: gzip\r\n" else "") +
                        "Content-Length: ${if (gz) indexGz.size else indexRaw.size}\r\n" +
                        "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
                )
                out.write(if (gz) indexGz else indexRaw)
                out.flush(); s.close()
            } else {
                respond(out, "404 Not Found", "text/plain", "404".toByteArray()); s.close()
            }
        } catch (_: Exception) {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private val indexRaw = indexHtml

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray) {
        out.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body); out.flush()
    }

    private fun respondJson(out: OutputStream, status: String, json: org.json.JSONObject) =
        respond(out, status, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))

    /** Seconds left of this source's PIN lockout, 0 when not locked. */
    private fun lockedRemainSec(source: String): Long {
        val state = failStates[source] ?: return 0
        synchronized(state) {
            val now = System.currentTimeMillis()
            return if (now < state.lockedUntil) (state.lockedUntil - now + 999) / 1000 else 0
        }
    }

    /** Record one PIN failure; returns (failure count, lock seconds just imposed). */
    private fun recordFailure(source: String): Pair<Int, Long> {
        val state = failStates.computeIfAbsent(source) { FailState() }
        synchronized(state) {
            val count = ++state.failures
            var lockSec = 0L
            if (count >= MAX_FAILURES) {
                val lockMs = minOf(BASE_LOCK_MS shl minOf(state.lockLevel, 10), MAX_LOCK_MS)
                state.lockLevel++
                state.failures = 0
                state.lockedUntil = System.currentTimeMillis() + lockMs
                lockSec = lockMs / 1000
            }
            return count to lockSec
        }
    }

    private fun clearFailures(source: String) {
        failStates[source]?.let { synchronized(it) { it.failures = 0; it.lockLevel = 0; it.lockedUntil = 0 } }
    }

    private fun pinMatches(given: String): Boolean = given.isNotEmpty() && MessageDigest.isEqual(
        Prefs.normalizePin(given).toByteArray(Charsets.UTF_8),
        Prefs.normalizePin(pin).toByteArray(Charsets.UTF_8)
    )

    /**
     * POST /upload: raw file body, PIN in the X-Vit-Pin header, percent-encoded
     * name in X-File-Name. Strong-PIN mode only; PIN failures count into the
     * same per-source lockout as WebSocket auth. The PIN is never logged.
     */
    private fun handleUpload(
        s: Socket, inp: InputStream, out: OutputStream,
        headers: Map<String, String>, method: String, source: String,
    ) {
        fun fail(status: String, msg: String, retry: Long = 0) {
            respondJson(out, status, org.json.JSONObject()
                .put("ok", false).put("m", msg).put("retry", retry))
            s.close()
        }
        if (method != "POST") return fail("405 Method Not Allowed", "上传请用 POST")
        if (!strongPin) {
            Diag.log("client", "文件上传被拒：未开启增强 PIN 来源=$source")
            return fail("403 Forbidden", "文件上传仅在增强 PIN 模式下可用，请先在手机上开启增强 PIN")
        }
        val remain = lockedRemainSec(source)
        if (remain > 0) {
            Diag.log("client", "文件上传 PIN 校验被锁定拒绝 来源=$source 剩余=${remain}秒")
            return fail("429 Too Many Requests", "尝试次数过多，已锁定，请 $remain 秒后再试", remain)
        }
        if (!pinMatches(headers["x-vit-pin"] ?: "")) {
            val (count, lockSec) = recordFailure(source)
            Diag.log("client", "文件上传 PIN 校验失败 第 $count 次 来源=$source" +
                if (lockSec > 0) " 已锁定 $lockSec 秒" else "")
            return fail("401 Unauthorized",
                if (lockSec > 0) "PIN 不正确，尝试次数过多，已锁定 $lockSec 秒" else "PIN 不正确", lockSec)
        }
        clearFailures(source)
        val declared = headers["content-length"]?.toLongOrNull() ?: -1L
        if (declared < 0) return fail("411 Length Required", "缺少文件大小（Content-Length）")
        if (declared > Uploads.MAX_BYTES) return fail("413 Payload Too Large", "文件超过 200MB 上限")
        s.soTimeout = 60000 // per-read timeout; large uploads over a tunnel are slow but steady
        try {
            val stored = Uploads.store(inp, headers["x-file-name"], declared)
            respondJson(out, "200 OK", org.json.JSONObject()
                .put("ok", true)
                .put("m", "已保存到 Download/vitRemote/${stored.name}")
                .put("name", stored.name)
                .put("size", stored.size)
                .put("apk", stored.apk))
        } catch (e: Uploads.UploadException) {
            Diag.log("client", "文件上传失败 来源=$source 原因=${e.message}")
            fail("${e.code} Error", e.message ?: "上传失败")
            return
        } catch (e: Exception) {
            Diag.logError("client", "文件上传异常 来源=$source", e)
            fail("500 Internal Server Error", "上传失败，请重试")
            return
        }
        s.close()
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) return null
            sb.append(b.toChar())
        }
    }

    private fun wsLoop(c: Client, inp: InputStream): String {
        val hdr = ByteArray(8)
        val mask = ByteArray(4)
        while (true) {
            readFully(inp, hdr, 2)
            val op = hdr[0].toInt() and 0x0F
            val masked = hdr[1].toInt() and 0x80 != 0
            var len = (hdr[1].toInt() and 0x7F).toLong()
            if (len == 126L) {
                readFully(inp, hdr, 2)
                len = ((hdr[0].toInt() and 0xFF) shl 8 or (hdr[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                readFully(inp, hdr, 8)
                len = 0; for (i in 0 until 8) len = (len shl 8) or (hdr[i].toLong() and 0xFF)
            }
            if (len > 1_000_000) return "消息过大"
            if (!c.authenticated && len > 256) return "认证消息过长"
            if (masked) readFully(inp, mask, 4)
            val data = ByteArray(len.toInt())
            readFully(inp, data, data.size)
            if (masked) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (op) {
                0x1 -> {
                    val msg = String(data, Charsets.UTF_8)
                    if (c.authenticated) {
                        listener.onText(c, msg)
                    } else {
                        // First message must be the PIN; anything else is dropped
                        // by closing, so unauthenticated sockets can neither
                        // control the phone nor receive screen/log data.
                        val fail = checkAuth(c, msg)
                        if (fail != null) return fail
                    }
                }
                0x8 -> { c.sendFrame(0x8, ByteArray(0)); return "网页主动关闭" }
                0x9 -> c.sendFrame(0xA, data)
                else -> if (!c.authenticated) return "未认证连接发送了非文本消息"
            }
        }
    }

    private fun authFailJson(message: String, retryAfterSec: Long): String =
        "{\"t\":\"auth\",\"ok\":false,\"m\":\"$message\",\"retry\":$retryAfterSec}"

    /**
     * Verify the first message ("auth:<pin>"). Returns null on success (client
     * promoted to the authenticated list), or the close reason on failure.
     * The PIN itself is never logged.
     */
    private fun checkAuth(c: Client, msg: String): String? {
        val remainSec = lockedRemainSec(c.addr)
        if (remainSec > 0) {
            Diag.log("client", "PIN 校验被锁定拒绝 来源=${c.addr} 剩余=${remainSec}秒")
            c.send(authFailJson("尝试次数过多，已锁定，请 $remainSec 秒后再试", remainSec))
            return "PIN 锁定中拒绝"
        }
        val given = if (msg.startsWith("auth:")) msg.substring(5) else ""
        if (!pinMatches(given)) {
            val (count, lockSec) = recordFailure(c.addr)
            Diag.log("client", "PIN 校验失败 第 $count 次 来源=${c.addr}" +
                if (lockSec > 0) " 已锁定 $lockSec 秒" else "")
            c.send(authFailJson(
                if (lockSec > 0) "PIN 不正确，尝试次数过多，已锁定 $lockSec 秒" else "PIN 不正确",
                lockSec
            ))
            return "PIN 校验失败"
        }
        if (clients.size >= MAX_AUTHED_CLIENTS) {
            Diag.log("client", "已认证连接已满（$MAX_AUTHED_CLIENTS 个），拒绝新连接 来源=${c.addr}")
            c.send(authFailJson("连接数已满（最多 $MAX_AUTHED_CLIENTS 个），请先断开其他设备", 0))
            return "连接数已满"
        }
        clearFailures(c.addr)
        c.authenticated = true
        c.lastControlAt = System.currentTimeMillis()
        pendingAuth.decrementAndGet()
        clients.add(c)
        // Heartbeat: the page pings every few seconds; silence means it is gone
        try { c.setTimeout(60000) } catch (_: Exception) {}
        c.send("{\"t\":\"auth\",\"ok\":true}")
        listener.onOpen(c)
        return null
    }

    private fun readFully(inp: InputStream, b: ByteArray, n: Int) {
        var off = 0
        while (off < n) {
            val r = inp.read(b, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
    }

    class Client(private val socket: Socket, private val out: OutputStream, val addr: String) {
        @Volatile var authenticated = false
        // Effective stream parameters for this client (custom settings merged
        // over the page's quality preset by RemoteService).
        @Volatile var liveWidth = 0          // effective encoder width, 0 = none yet
        @Volatile var liveHeight = 0         // effective encoder height, 0 = derive
        @Volatile var kbps = 2000
        @Volatile var fps = 30
        /** Requested size box behind liveWidth/liveHeight (0 side = derive);
         *  the encoder re-fits it on rotation. */
        @Volatile var boxWidth = 0
        @Volatile var boxHeight = 0
        /** True while this client wants the stream (V width > 0). Separate
         *  from liveWidth so applying custom settings to a hidden/background
         *  page does not restart its stream. */
        @Volatile var watching = false
        // Last quality preset (V) this page announced: the base that custom
        // settings override field by field.
        @Volatile var baseWidth = 0
        @Volatile var baseKbps = 2000
        @Volatile var baseFps = 30
        @Volatile var vSeen = false          // first V of this connection handled
        /** Page explicitly picked a different preset after connecting: it
         *  wins for this session only, persisted custom settings stay. */
        @Volatile var streamOverride = false
        @Volatile var lastFrameCrc = 0L
        @Volatile var audioOn = false        // this client wants the PCM audio stream (binary type 5)
        /** Last control command time (heartbeat/info do not count); for idle disconnect. */
        @Volatile var lastControlAt = System.currentTimeMillis()

        fun setTimeout(ms: Int) { socket.soTimeout = ms }

        // ---- Video: frames go through a small queue sent by a dedicated thread, so a slow
        // viewer never blocks the encoder. When the queue backs up, P-frames are dropped
        // until the next keyframe => latency stays low instead of growing.
        @Volatile var needKey = true
        private val vq = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        private var vThread: Thread? = null

        /** Returns false if a keyframe is needed to resync this viewer. */
        fun queueVideo(data: ByteArray, key: Boolean, config: Boolean): Boolean {
            if (config) { vq.clear(); vq.offer(data); needKey = true; startSender(); return true }
            if (key) {
                if (vq.size > 2) vq.clear()
                needKey = false
            } else if (needKey) return false
            else if (vq.size > 2) { vq.clear(); needKey = true; return false }
            vq.offer(data)
            startSender()
            return true
        }

        @Synchronized private fun startSender() {
            if (vThread != null) return
            vThread = Thread({
                try {
                    while (!socket.isClosed) sendFrame(0x2, vq.take())
                } catch (_: InterruptedException) {}
            }, "vit-send").apply { isDaemon = true; start() }
        }

        fun send(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
        fun sendBin(data: ByteArray) = sendFrame(0x2, data)

        @Synchronized
        fun sendFrame(op: Int, data: ByteArray) {
            if (socket.isClosed) return
            val n = data.size
            val hl = if (n < 126) 2 else if (n < 65536) 4 else 10
            // Header + payload in one write => one TCP packet for small messages
            val buf = ByteArray(hl + n)
            buf[0] = (0x80 or op).toByte()
            when (hl) {
                2 -> buf[1] = n.toByte()
                4 -> { buf[1] = 126; buf[2] = (n shr 8).toByte(); buf[3] = n.toByte() }
                else -> { buf[1] = 127; for (i in 0 until 8) buf[2 + i] = (n.toLong() shr (56 - 8 * i)).toByte() }
            }
            System.arraycopy(data, 0, buf, hl, n)
            try { out.write(buf); out.flush() } catch (_: Exception) { close() }
        }

        fun close() {
            try { socket.close() } catch (_: Exception) {}
            vThread?.interrupt()
        }
    }
}
