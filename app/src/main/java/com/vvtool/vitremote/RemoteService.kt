package com.vvtool.vitremote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.math.hypot
import kotlin.math.roundToInt

class RemoteService : AccessibilityService(), WebServer.Listener {

    companion object {
        @Volatile var instance: RemoteService? = null
            private set
        @Volatile var lastError: String? = null

        const val CH_A11Y = "无障碍"
        const val CH_ROOT = "Root"
        const val CH_SYS = "系统"

        /** Floating-cursor colour档位 (Prefs.cursorColor index). */
        val CURSOR_COLORS = intArrayOf(
            Color.rgb(33, 150, 243),   // blue
            Color.rgb(244, 67, 54),    // red
            Color.rgb(76, 175, 80),    // green
            Color.rgb(255, 152, 0),    // orange
            Color.rgb(255, 255, 255),  // white
        )

        /** First byte is the type: 1 = live frame, 2 = full screenshot. Rest is JPEG. */
        fun jpeg(b: Bitmap, q: Int, type: Int): ByteArray {
            val bo = ByteArrayOutputStream(64 * 1024)
            bo.write(type)
            b.compress(Bitmap.CompressFormat.JPEG, q, bo)
            return bo.toByteArray()
        }
    }

    /** Result of one control action: ok, Chinese message, channel that did it. */
    private data class Res(val ok: Boolean, val m: String, val ch: String)

    private var server: WebServer? = null
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private val capThread = HandlerThread("vit-cap").apply { start() }
    private val cap = Handler(capThread.looper)
    private val bgThread = HandlerThread("vit-bg").apply { start() }
    private val bg = Handler(bgThread.looper)

    // Typing cache: the node's text/selection can lag behind fast keystrokes,
    // so build on what we last set (only for a short window).
    private var typedText: String? = null
    private var typedSelStart = 0
    private var typedSelEnd = 0
    private var typedAt = 0L
    @Volatile private var lastLive: ByteArray? = null
    @Volatile private var videoFailed = false
    @Volatile private var foregroundPkg = ""
    private var lastConsentAsk = 0L
    private val startedAt = SystemClock.elapsedRealtime()

    // Server timers / screen wake state
    @Volatile private var serverStartedAt = 0L
    @Volatile private var autoOffGen = 0
    private var keepLock: PowerManager.WakeLock? = null
    private val keepLockSync = Any()
    private var lastConnectToastAt = 0L
    private var lastDisconnectToastAt = 0L

    // Accessibility screenshot loop state (only touched on the cap thread)
    private var capturing = false
    private class ShotWaiter(val client: WebServer.Client, val cb: ((Boolean, String) -> Unit)?)
    private val fullWaiters = ArrayList<ShotWaiter>()

    val running get() = server != null
    val clientCount get() = server?.clients?.size ?: 0

    // Floating cursor overlay (all view work on the main thread; the
    // percent position is kept so rotation repositions it correctly).
    private var cursorView: CursorView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    @Volatile private var cursorX = 5000 // 0..10000
    @Volatile private var cursorY = 5000
    @Volatile private var cursorState = 0 // 0 move, 1 pressed, 2 long/drag, 3 hidden
    @Volatile private var cursorSeen = false
    @Volatile private var lastCursorAt = 0L
    @Volatile private var cursorHiddenForShot = false
    private val cursorUpdatePending = AtomicBoolean(false)

    override fun onServiceConnected() {
        Diag.init(this)
        Uploads.init(this)
        instance = this
        prefs = Prefs(this)
        Diag.log("service", "无障碍服务已连接，Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
        applyConfig()
        bg.postDelayed(idleWatchdog, 20000)
        if (prefs.rootEnabled) Thread {
            val ok = RootShell.check()
            Diag.log("控制", "输入通道=${if (ok) "root（实时拖拽仍走无障碍）" else "无障碍（root 不可用已回退）"}")
        }.start()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = e.packageName?.toString()
            if (!pkg.isNullOrBlank()) foregroundPkg = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Reposition the cursor from its percent coordinates in the new
        // orientation (screen size is read fresh when placing it).
        if (::prefs.isInitialized && prefs.showCursor && cursorSeen)
            main.post { placeCursor() }
        // Push fresh size/orientation at once: the web page otherwise keeps
        // the old aspect for up to 4 s (heartbeat) and clicks map wrong.
        if (::prefs.isInitialized) {
            server?.clients?.forEach { it.send(info(it)) }
            updateCapture()
        }
    }

    override fun onDestroy() {
        removeCursorView()
        stopServer()
        releaseKeepScreen()
        bg.removeCallbacksAndMessages(null)
        capThread.quitSafely()
        bgThread.quitSafely()
        main.removeCallbacksAndMessages(null)
        // On rebind the new instance may be assigned before the old one is destroyed
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Start/stop/restart the server according to the current settings. */
    fun applyConfig(attempt: Int = 0) {
        main.removeCallbacksAndMessages(null)
        stopServer()
        if (!prefs.enabled) { Diag.log("server", "网页服务器开关已关，不启动"); return }
        try {
            val html = assets.open("index.html").use { it.readBytes() }
            server = WebServer(prefs.port, prefs.pin, prefs.strongPin, html, this).also { it.start() }
            lastError = null
            serverStartedAt = SystemClock.elapsedRealtime()
            Diag.log("server", "网页服务器已启动 端口=${prefs.port} 地址=${Prefs.localIps().joinToString(",")} " +
                "PIN模式=${if (prefs.strongPin) "增强16位" else "6位数字"}")
            scheduleAutoOff()
            updateKeepScreen()
            // Background update hint for the web page; failure never affects streaming
            if (prefs.autoUpdate) Updater.checkAsync(this, false)
        } catch (e: Exception) {
            server = null
            lastError = "端口 ${prefs.port} 打开失败（可能被占用）：${e.message}"
            Diag.logError("server", "网页服务器启动失败 端口=${prefs.port}", e)
            // The old instance may still hold the port for a moment => retry
            if (attempt < 5) main.postDelayed({ applyConfig(attempt + 1) }, 1000)
        }
    }

    private fun stopServer() {
        autoOffGen++
        bg.removeCallbacks(autoOffRunnable)
        if (server != null) Diag.log("server", "网页服务器已停止")
        server?.stop()
        server = null
        CaptureService.instance?.stopAudio()
        updateKeepScreen()
    }

    /** Settings that apply live without restarting (and disconnecting) the server. */
    fun onSettingsChanged() {
        if (!::prefs.isInitialized) return
        updateKeepScreen()
        scheduleAutoOff()
        if (prefs.autoUpdate) Updater.checkAsync(this, false)
    }

    // ================= Timers: idle disconnect + auto-off =================

    private val idleWatchdog = object : Runnable {
        override fun run() {
            try {
                val idleMin = if (::prefs.isInitialized) prefs.idleMin else 0
                if (idleMin > 0) {
                    val limit = idleMin * 60000L
                    val now = System.currentTimeMillis()
                    server?.clients?.forEach { c ->
                        if (now - c.lastControlAt > limit) {
                            Diag.log("client", "客户端空闲超过 $idleMin 分钟无控制指令，自动断开 来源=${c.addr}")
                            c.send(DeviceInfo.toJson(mapOf(
                                "t" to "err",
                                "m" to "超过 $idleMin 分钟无操作，已自动断开连接"
                            )))
                            c.close()
                        }
                    }
                }
            } catch (_: Exception) {}
            bg.postDelayed(this, 20000)
        }
    }

    private val autoOffRunnable = Runnable {
        val gen = autoOffGen
        if (server == null) return@Runnable
        Diag.log("server", "网页服务器已按定时自动关闭（${prefs.autoOffMin} 分钟）")
        notifyAll("err", "服务器已按定时自动关闭")
        main.post {
            if (gen != autoOffGen) return@post
            prefs.enabled = false
            Toast.makeText(this, "vitRemote 网页服务器已按定时自动关闭", Toast.LENGTH_LONG).show()
            applyConfig()
        }
    }

    private fun scheduleAutoOff() {
        bg.removeCallbacks(autoOffRunnable)
        if (server == null || !::prefs.isInitialized || prefs.autoOffMin <= 0) return
        val deadline = serverStartedAt + prefs.autoOffMin * 60000L
        val remain = deadline - SystemClock.elapsedRealtime()
        // Already past the deadline (setting shortened while running): give a
        // short grace period instead of cutting the connection instantly.
        bg.postDelayed(autoOffRunnable, if (remain > 0) remain else 10000)
    }

    // ================= Screen wake / keep-on =================

    private fun screenOn(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    private fun locked(): Boolean =
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        if (screenOn()) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE, "vit:wake"
        ).acquire(3000)
    }

    @Suppress("DEPRECATION")
    private fun updateKeepScreen() {
        synchronized(keepLockSync) {
            val want = ::prefs.isInitialized && prefs.keepScreenOn && clientCount > 0
            if (want) {
                if (keepLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    keepLock = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                        "vit:keep"
                    ).apply { setReferenceCounted(false) }
                }
                if (keepLock?.isHeld != true) {
                    try { keepLock?.acquire() } catch (_: Exception) {}
                    Diag.log("server", "保持亮屏已生效（有客户端连接）")
                }
            } else if (keepLock?.isHeld == true) {
                try { keepLock?.release() } catch (_: Exception) {}
                Diag.log("server", "保持亮屏已释放")
            }
        }
    }

    private fun releaseKeepScreen() {
        synchronized(keepLockSync) {
            if (keepLock?.isHeld == true) try { keepLock?.release() } catch (_: Exception) {}
            keepLock = null
        }
    }

    private fun toastThrottled(connect: Boolean, msg: String) {
        main.post {
            val now = SystemClock.elapsedRealtime()
            if (connect) {
                if (now - lastConnectToastAt < 3000) return@post
                lastConnectToastAt = now
            } else {
                if (now - lastDisconnectToastAt < 3000) return@post
                lastDisconnectToastAt = now
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // ================= WebSocket =================

    override fun onOpen(c: WebServer.Client) {
        Diag.log("client", "网页客户端已连接 ${c.addr} 当前=$clientCount")
        if (prefs.wakeOnConnect && !screenOn()) {
            wakeScreen()
            Diag.log("client", "客户端连接，唤醒屏幕")
        }
        updateKeepScreen()
        toastThrottled(true, "vitRemote 网页客户端已连接（当前 $clientCount 个）")
        // Seed persisted custom stream settings (not watching yet: the
        // stream still starts on the page's first V, as before).
        applyToClient(c)
        c.send(info(c))
    }

    override fun onClose(c: WebServer.Client, reason: String) {
        Diag.log("client", "网页客户端已断开 ${c.addr} 原因=$reason 当前=$clientCount")
        cap.post { fullWaiters.removeAll { it.client === c } }
        if (server?.clients?.none { it.audioOn } != false) CaptureService.instance?.stopAudio()
        // No client left: lift a possibly still-held real-time finger so it
        // (and the gesture queue behind it) cannot stay stuck down.
        if (clientCount == 0) {
            endTouchOnDisconnect()
            main.post { hideCursorView() } // nobody watching: no cursor
        }
        updateKeepScreen()
        toastThrottled(false, "vitRemote 网页客户端已断开（当前 $clientCount 个）")
        updateCapture()
    }

    /** Video path failed: keep the socket, fall back to accessibility JPEG frames. */
    fun onVideoFailed(msg: String) {
        if (!videoFailed) {
            videoFailed = true
            Diag.log("capture", "切换到 JPEG 截图回退：$msg")
            notifyAll("err", msg)
            server?.clients?.forEach { it.send(info(it)) }
        }
        if (Build.VERSION.SDK_INT >= 30) cap.post { capture() }
    }

    fun onVideoOk() {
        if (videoFailed) {
            videoFailed = false
            Diag.log("capture", "视频编码恢复，退出 JPEG 回退")
            server?.clients?.forEach { it.send(info(it)) }
        }
    }

    fun broadcastAudio(data: ByteArray) {
        server?.clients?.forEach { if (it.audioOn) it.sendBin(data) }
    }

    fun onAudioFailed(msg: String) {
        server?.clients?.forEach { it.audioOn = false }
        notifyAll("err", msg)
        server?.clients?.forEach { it.send(info(it)) }
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    private fun captureMode() = when {
        CaptureService.instance != null && !videoFailed -> "H.264 视频"
        CaptureService.instance != null -> "JPEG 截图（视频失败回退）"
        Build.VERSION.SDK_INT >= 30 -> "JPEG 截图（开启屏幕采集后为视频）"
        else -> "需要屏幕采集授权"
    }

    private fun info(c: WebServer.Client? = null): String {
        val sz = DeviceInfo.screenSize(this)
        val latest = Updater.last?.latestVersion ?: prefs.lastKnownLatest
        val ver = appVersion()
        val cs = CaptureService.instance
        return DeviceInfo.json(
            this, mapOf(
                "clients" to clientCount,
                "svcUptime" to (SystemClock.elapsedRealtime() - startedAt) / 1000,
                "capture" to captureMode(),
                "video" to (CaptureService.instance != null && !videoFailed),
                "encMs" to (CaptureService.instance?.encMs?.toInt() ?: 0),
                // Custom stream settings: set* = persisted setting (0 =
                // automatic / web preset), act* = actual encoder values
                // (actFps measured output rate, actKbps measured bitrate
                // falling back to the configured one; all act* are 0 while
                // no encoder is running).
                "setW" to prefs.streamWidth,
                "setH" to prefs.streamHeight,
                "setFps" to prefs.streamFps,
                "setKbps" to prefs.streamKbps,
                "aspectLock" to prefs.aspectLock,
                "cursorOn" to prefs.showCursor,
                "gameCompat" to prefs.gameCompat,
                "sendevent" to prefs.useSendevent,
                "cursorSize" to prefs.cursorSize,
                "cursorColor" to prefs.cursorColor,
                "actW" to (cs?.actW ?: 0),
                "actH" to (cs?.actH ?: 0),
                "actFps" to (cs?.measuredFps ?: 0),
                "actKbps" to (cs?.let { if (it.measuredKbps > 0) it.measuredKbps else it.actKbpsSet } ?: 0),
                "touch" to (Build.VERSION.SDK_INT >= 26),
                "w" to sz.x, "h" to sz.y,
                "ver" to ver,
                "screenOn" to screenOn(),
                "locked" to locked(),
                "orientation" to if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    "landscape" else "portrait",
                "foreground" to foregroundPkg,
                "rootOn" to prefs.rootEnabled,
                "rootAvail" to RootShell.available,
                "inputChannel" to if (rootActive()) "Root" else "无障碍",
                "strongPin" to prefs.strongPin,
                "audioOn" to (c?.audioOn ?: (server?.clients?.any { it.audioOn } == true)),
                "idleMin" to prefs.idleMin,
                "autoOffMin" to prefs.autoOffMin,
                "wakeOnConnect" to prefs.wakeOnConnect,
                "keepScreenOn" to prefs.keepScreenOn,
                "updateAvailable" to (latest.isNotEmpty() && Updater.isNewer(latest, ver)),
                "latestVersion" to latest
            )
        )
    }

    private fun err(c: WebServer.Client, m: String) =
        c.send(DeviceInfo.toJson(mapOf("t" to "err", "m" to m)))

    fun notifyAll(type: String, m: String) {
        val s = DeviceInfo.toJson(mapOf("t" to type, "m" to m))
        server?.clients?.forEach { it.send(s) }
    }

    private fun rootActive() = prefs.rootEnabled && RootShell.available

    private fun px(v: Int, max: Int) = (v.coerceIn(0, 10000) * (max - 1) / 10000f).roundToInt()

    // ================= Legacy single-char protocol (kept compatible) =================

    override fun onText(c: WebServer.Client, msg: String) {
        if (msg.isEmpty()) return
        if (msg.startsWith("J:")) {
            handleJson(c, msg.substring(2))
            return
        }
        val arg = if (msg.length > 2) msg.substring(2) else ""
        try {
            // Control commands reset the idle timer; heartbeat/info/diag/stream do not
            if (msg[0] in "atlsevxbPcdmu") c.lastControlAt = System.currentTimeMillis()
            if (msg[0] in "atlsdP") typedText = null // focus/content may change
            when (msg[0]) {
                'a' -> { val r = globalAct(arg, legacyPower = true); if (!r.ok) err(c, r.m) }
                't' -> { val p = nums(arg); tapLegacy(p[0], p[1]) }
                'l' -> { val p = nums(arg); longLegacy(p[0], p[1]) }
                's' -> {
                    val p = nums(arg)
                    val ms = p.getOrElse(4) { 250 }
                    if (!rootSwipe(p[0], p[1], p[2], p[3], ms))
                        gesture10000(p[0], p[1], p[2], p[3], ms, easeIn = true) {}
                }
                'v' -> volumeAct(arg)
                'x' -> { val r = insertText(msg.substring(2)); if (!r.ok) err(c, r.m) }
                'b' -> { val r = backspaceAct(1); if (!r.ok) err(c, r.m) }
                'P' -> { val r = powerToggle(); if (!r.ok) err(c, r.m) }
                'e' -> { val r = enterAct(); if (!r.ok) err(c, r.m) }
                'i' -> c.send(info(c))
                'c' -> requestFull(c, null)
                'd' -> { val p = nums(arg); touch(0, p[0], p[1]) }
                'm' -> { val p = nums(arg); touch(1, p[0], p[1]) }
                'u' -> { val p = nums(arg); touch(2, p[0], p[1]) }
                'V' -> {
                    // V:width,kbps,fps[,custom]  (width 0 = stop watching)
                    // Priority vs persisted custom settings (streamSet / app):
                    //  - no custom set: exactly the old behaviour;
                    //  - first V of a connection is the page announcing its
                    //    preset: custom fields win, the rest come from V, so
                    //    a customised stream survives reconnects;
                    //  - a later V with different values is the user picking
                    //    a preset: it wins for this session only and never
                    //    overwrites the persisted custom settings (an old
                    //    page is never locked out by them);
                    //  - re-announcing the same V (tab visible again) keeps
                    //    the current effective settings;
                    //  - V with a 4th "1"/"custom" field also persists the
                    //    preset as the custom setting for everyone.
                    val p = arg.split(',').map { it.trim() }
                    val rawW = p.getOrNull(0)?.toIntOrNull() ?: 0
                    if (rawW <= 0) {
                        c.watching = false
                        updateCapture()
                    } else {
                        val w = rawW.coerceIn(0, 1440)
                        val kb = (p.getOrNull(1)?.toIntOrNull() ?: 2000).coerceIn(200, 20000)
                        val fp = (p.getOrNull(2)?.toIntOrNull() ?: 30).coerceIn(5, 60)
                        val customMark = p.getOrNull(3)?.let {
                            it == "1" || it.equals("custom", ignoreCase = true)
                        } == true
                        val sameAsBase = c.vSeen && w == c.baseWidth && kb == c.baseKbps && fp == c.baseFps
                        val wasWatching = c.watching
                        c.baseWidth = w; c.baseKbps = kb; c.baseFps = fp
                        c.watching = true
                        c.lastFrameCrc = 0
                        when {
                            customMark -> {
                                prefs.streamWidth = w
                                prefs.streamHeight = 0
                                prefs.streamFps = fp
                                prefs.streamKbps = kb
                                c.vSeen = true
                                Diag.log("stream", "网页 V 带 custom 标记，已持久化为自定义 ${w}宽 ${kb}kbps ${fp}fps")
                                applyStreamSettings()
                            }
                            !c.vSeen -> {
                                c.vSeen = true
                                c.streamOverride = false
                                applyToClient(c)
                                updateCapture()
                            }
                            sameAsBase -> {
                                applyToClient(c)
                                updateCapture()
                            }
                            else -> {
                                c.streamOverride = true
                                applyToClient(c)
                                Diag.log("stream", "网页改画质预设 ${w}宽 ${kb}kbps ${fp}fps（仅本会话，不覆盖自定义设置）")
                                updateCapture()
                            }
                        }
                        if (!wasWatching) {
                            consentAsked = false
                            val cs = CaptureService.instance
                            val cfg = cs?.config
                            if (cfg != null) { c.queueVideo(cfg, false, true); cs.requestKeyFrame() }
                            else lastLive?.let { c.sendBin(it) } // last JPEG frame for a static screen
                        }
                    }
                }
                'C' -> onCursor(arg) // floating cursor position, no ack, no log
                'K' -> sendKeyframe(c) // resend encoder config + request IDR for this client
                'p' -> c.send("{\"t\":\"pong\"}")
                'g' -> c.send(DeviceInfo.toJson(mapOf("t" to "diag", "m" to Diag.recent(80))))
            }
        } catch (e: Exception) {
            Diag.logError("control", "网页控制指令异常 类型=${msg.firstOrNull()}", e)
            err(c, "操作失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun nums(s: String) = s.split(',').map { it.trim().toInt() }

    /** Game-compat coordinate clamp: keep taps off the edge gesture zones. */
    private fun clampCompat(v: Int) =
        if (prefs.gameCompat) v.coerceIn(30, 9970) else v.coerceIn(0, 10000) // 0.3% edge guard only: 1.5% shifted landscape taps up to 42px onto neighbour cards

    private fun rootTap(x: Int, y: Int): Boolean {
        if (!rootActive()) return false
        val sz = DeviceInfo.screenSize(this)
        val cx = clampCompat(x); val cy = clampCompat(y)
        // Compat: same-point swipe with a human-like 70..130 ms press instead
        // of `input tap` (near-zero duration synthetic touch).
        val ok = if (prefs.gameCompat) {
            val ms = 70 + (SystemClock.uptimeMillis() % 61).toInt()
            Diag.log("control", "点击 通道=Root(兼容) 坐标=$cx,$cy 时长=${ms}ms")
            RootShell.swipe(px(cx, sz.x), px(cy, sz.y), px(cx, sz.x), px(cy, sz.y), ms)
        } else RootShell.tap(px(cx, sz.x), px(cy, sz.y))
        return ok
    }

    private fun rootSwipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean {
        if (!rootActive()) return false
        val sz = DeviceInfo.screenSize(this)
        return RootShell.swipe(px(clampCompat(x1), sz.x), px(clampCompat(y1), sz.y), px(clampCompat(x2), sz.x), px(clampCompat(y2), sz.y), ms)
    }

    private fun tapLegacy(x: Int, y: Int) {
        if (!rootTap(x, y)) gesture10000(x, y, x, y, 80, easeIn = false) {}
    }

    private fun longLegacy(x: Int, y: Int) {
        if (!rootSwipe(x, y, x, y, 700)) gesture10000(x, y, x, y, 700, easeIn = false) {}
    }

    /** Resend the encoder config to one client and request an IDR frame. */
    private fun sendKeyframe(c: WebServer.Client): Res {
        val cs = CaptureService.instance
            ?: return Res(false, "尚未开启屏幕采集，暂无视频流", CH_SYS)
        val cfg = cs.config
        if (cfg != null) c.queueVideo(cfg, false, true)
        cs.requestKeyFrame()
        return if (cfg != null) Res(true, "已重发编码配置并请求关键帧", CH_SYS)
        else Res(false, "编码器尚未就绪，已请求关键帧", CH_SYS)
    }

    // ================= JSON protocol: J:{id,a,...} -> {"t":"ack",...} =================
    // Coordinates are 0..10000 integers. Every command gets exactly one ack
    // with a Chinese result and the channel that performed it. Logs record the
    // action name only — never typed text, clipboard or UI content.

    private fun ack(c: WebServer.Client, id: Long, r: Res, data: JSONObject? = null) {
        val o = JSONObject()
            .put("t", "ack").put("id", id).put("ok", r.ok).put("m", r.m).put("ch", r.ch)
        if (data != null) o.put("data", data)
        c.send(o.toString())
    }

    private fun handleJson(c: WebServer.Client, json: String) {
        var id = -1L
        var action = ""
        val t0 = SystemClock.uptimeMillis()
        val sent = AtomicBoolean(false)
        fun done(r: Res, data: JSONObject? = null) {
            if (!sent.compareAndSet(false, true)) return
            val took = SystemClock.uptimeMillis() - t0
            if (!r.ok) Diag.log("control", "J指令 $action 失败 通道=${r.ch} 耗时=${took}ms 原因=${r.m}")
            else if (action in setOf("tap", "tapMany", "long", "drag", "swipe", "hold"))
                Diag.log("control", "J指令 $action 通道=${r.ch} 收到到ack=${took}ms")
            ack(c, id, r, data)
        }
        try {
            val o = JSONObject(json)
            id = o.optLong("id", -1)
            action = o.optString("a")
            // Idle timer: everything except info/diag/keyframe counts as control
            if (action !in setOf("info", "diag", "keyframe"))
                c.lastControlAt = System.currentTimeMillis()
            if (action in setOf("tap", "long", "drag", "swipe", "pinch", "dragPath", "multiTouch", "hold",
                    "global", "key", "combo", "tapText"))
                typedText = null

            fun xi(name: String): Int? =
                if (o.has(name)) clampCompat(o.optInt(name)) else null
            fun msOf(def: Int): Int = o.optInt("ms", def).coerceIn(16, 5000)
            fun needXY(): Pair<Int, Int>? {
                val x = xi("x"); val y = xi("y")
                if (x == null || y == null) { done(Res(false, "参数缺失：需要 x、y 坐标", CH_SYS)); return null }
                return x to y
            }
            fun needXY2(): IntArray? {
                val v = intArrayOf(xi("x1") ?: -1, xi("y1") ?: -1, xi("x2") ?: -1, xi("y2") ?: -1)
                if (v.any { it < 0 }) { done(Res(false, "参数缺失：需要 x1、y1、x2、y2 坐标", CH_SYS)); return null }
                return v
            }
            // Gesture with ack from the dispatch callback; root swipe as fallback
            fun gestureAck(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int, easeIn: Boolean, okMsg: String) {
                if (prefs.gameCompat || rootActive()) {
                    // Root-first: with root enhancement on, gestures go
                    // through the resident su shell (async dispatch);
                    // accessibility is only the no-root fallback.
                    // Async root dispatch + immediate ack: waiting for the
                    // `input` process and the swipe itself before acking
                    // serialized quick plays behind each other.
                    val sz = DeviceInfo.screenSize(this@RemoteService)
                    val ok = rootActive() && RootShell.swipeAsync(
                        px(x1, sz.x), px(y1, sz.y), px(x2, sz.x), px(y2, sz.y), ms)
                    Diag.log("control", "手势 通道=${if (ok) "Root异步(兼容)" else "无障碍单笔(兼容)"} " +
                        "坐标=$x1,$y1->$x2,$y2 时长=${ms}ms")
                    if (ok) done(Res(true, "$okMsg（已发送）", CH_ROOT))
                    else gesture10000(x1, y1, x2, y2, ms, easeIn) { gok ->
                        done(if (gok) Res(true, okMsg, CH_A11Y)
                             else Res(false, "手势执行失败（被系统取消）", CH_A11Y))
                    }
                    return
                }
                gesture10000(x1, y1, x2, y2, ms, easeIn) { ok ->
                    if (ok) done(Res(true, okMsg, CH_A11Y))
                    else bg.post { // root fallback is synchronous; keep it off the main thread
                        if (rootSwipe(x1, y1, x2, y2, ms))
                            done(Res(true, "$okMsg（无障碍手势失败，已用 Root 回退）", CH_ROOT))
                        else done(Res(false, "手势执行失败（被系统取消）", CH_A11Y))
                    }
                }
            }

            when (action) {
                "tap" -> {
                    val (x, y) = needXY() ?: return
                    if (prefs.gameCompat || rootActive()) {
                        // Root-first async path (same as compat real-time):
                        // ack on dispatch, not after the swipe lands.
                        val sz = DeviceInfo.screenSize(this@RemoteService)
                        val ms = if (prefs.gameCompat) 70 + (SystemClock.uptimeMillis() % 61).toInt() else 60
                        val ok = rootActive() &&
                            RootShell.tapAsync(px(x, sz.x), px(y, sz.y), ms)
                        Diag.log("control", "点击 通道=${if (ok) "Root异步(兼容)" else "无障碍单笔(兼容)"} 坐标=$x,$y 时长=${ms}ms")
                        if (ok) done(Res(true, "已点击（已发送）", CH_ROOT))
                        else gestureAck(x, y, x, y, ms, false, "已点击")
                    } else if (rootTap(x, y)) done(Res(true, "已点击", CH_ROOT))
                    else gestureAck(x, y, x, y, 80, false, "已点击")
                }
                "tapMany" -> {
                    // Quick multi-tap for card selection: all points in one
                    // command, spaced server-side, acked on dispatch so the
                    // agent does not wait a full input-process round trip
                    // per card.
                    val pts = parsePoints(o.optJSONArray("points"))
                    if (pts == null || pts.size !in 1..64) {
                        done(Res(false, "tapMany 需要 points 数组（1..64 个点）", CH_SYS)); return
                    }
                    val gap = o.optInt("intervalMs", 120).coerceIn(0, 2000)
                    val ms = o.optInt("ms", 80).coerceIn(30, 1000)
                    val clamped = pts.map { clampCompat(it.first) to clampCompat(it.second) }
                    val sz = DeviceInfo.screenSize(this@RemoteService)
                    val ok = rootActive() && RootShell.tapManyAsync(
                        clamped.map { px(it.first, sz.x) to px(it.second, sz.y) }, ms, gap)
                    Diag.log("control", "连点 ${clamped.size}点 间隔=${gap}ms 通道=" +
                        if (ok) "Root异步序列" else "无障碍队列")
                    if (ok) done(Res(true, "已发送 ${clamped.size} 次点击", CH_ROOT))
                    else {
                        // No root: queue single strokes back to back.
                        fun step(i: Int) {
                            if (i >= clamped.size) {
                                done(Res(true, "已点击 ${clamped.size} 次", CH_A11Y)); return
                            }
                            val (x, y) = clamped[i]
                            gesture10000(x, y, x, y, ms, easeIn = false) {
                                if (gap > 0) main.postDelayed({ step(i + 1) }, gap.toLong())
                                else step(i + 1)
                            }
                        }
                        step(0)
                    }
                }
                "long" -> {
                    val (x, y) = needXY() ?: return
                    val ms = msOf(600)
                    if (rootSwipe(x, y, x, y, ms)) done(Res(true, "已长按", CH_ROOT))
                    else gestureAck(x, y, x, y, ms, false, "已长按")
                }
                "drag" -> {
                    val v = needXY2() ?: return
                    gestureAck(v[0], v[1], v[2], v[3], msOf(600), false, "已拖拽")
                }
                "swipe" -> {
                    val v = needXY2() ?: return
                    gestureAck(v[0], v[1], v[2], v[3], msOf(300), true, "已滑动")
                }
                "pinch" -> {
                    val (x, y) = needXY() ?: return
                    val scale = o.optDouble("scale", 1.0)
                    if (scale.isNaN() || scale <= 0.05 || scale > 20 || kotlin.math.abs(scale - 1.0) < 0.01) {
                        done(Res(false, "缩放比例无效", CH_SYS)); return
                    }
                    pinchGesture(x, y, scale, msOf(500)) { ok ->
                        done(if (ok) Res(true, if (scale > 1) "已双指张开" else "已双指捏合", CH_A11Y)
                        else Res(false, "双指手势执行失败（被系统取消）", CH_A11Y))
                    }
                }
                "dragPath" -> {
                    val pts = parsePoints(o.optJSONArray("points"))
                    if (pts == null || pts.size !in 2..200) {
                        done(Res(false, "dragPath 需要 points 数组（2..200 个点）", CH_SYS)); return
                    }
                    val ms = o.optInt("ms", 600).coerceIn(16, 10000)
                    dragPathGesture(pts, ms) { ok ->
                        done(if (ok) Res(true, "已拖拽", CH_A11Y)
                        else Res(false, "拖拽手势执行失败（被系统取消或手势队列已满）", CH_A11Y))
                    }
                }
                "multiTouch" -> {
                    val arr = o.optJSONArray("fingers")
                    if (arr == null || arr.length() !in 1..5) {
                        done(Res(false, "multiTouch 需要 fingers 数组（1..5 指）", CH_SYS)); return
                    }
                    // Each finger: points 1..200, ms 1..10000, delay 0..10000
                    val fingers = ArrayList<Triple<List<Pair<Int, Int>>, Int, Int>>()
                    var bad = false
                    for (i in 0 until arr.length()) {
                        val f = arr.optJSONObject(i)
                        if (f == null) { bad = true; break }
                        val pts = parsePoints(f.optJSONArray("points"))
                        if (pts == null || pts.size !in 1..200) { bad = true; break }
                        fingers += Triple(
                            pts,
                            f.optInt("ms", o.optInt("ms", 500)).coerceIn(1, 10000),
                            f.optInt("delay", 0).coerceIn(0, 10000)
                        )
                    }
                    if (bad) {
                        done(Res(false, "multiTouch 每指需要 points 数组（1..200 个点）", CH_SYS)); return
                    }
                    multiTouchGesture(fingers) { ok ->
                        done(if (ok) Res(true, "已执行多指触控", CH_A11Y)
                        else Res(false, "多指手势执行失败（被系统取消或手势队列已满）", CH_A11Y))
                    }
                }
                "hold" -> {
                    val (x, y) = needXY() ?: return
                    val ms = o.optInt("ms", 600).coerceIn(1, 10000)
                    holdGesture(x, y, ms) { ok ->
                        done(if (ok) Res(true, "已按住", CH_A11Y)
                        else Res(false, "按住手势执行失败（被系统取消或手势队列已满）", CH_A11Y))
                    }
                }
                "global" -> done(globalAct(o.optString("name"), legacyPower = false))
                "volume" -> done(volumeAct(o.optString("name")))
                "power" -> done(powerToggle())
                "wake" -> done(wakeAct())
                "text" -> {
                    val s = o.optString("s")
                    if (s.isEmpty()) done(Res(false, "文本为空", CH_SYS))
                    else if (s.length > 20000) done(Res(false, "文本太长（上限 20000 字）", CH_SYS))
                    else done(insertText(s))
                }
                "backspace" -> done(backspaceAct(o.optInt("n", 1).coerceIn(1, 1000)))
                "enter" -> done(enterAct())
                "key" -> done(keyAct(o.optString("name")))
                "combo" -> {
                    val arr = o.optJSONArray("keys")
                    val keys = ArrayList<String>()
                    if (arr != null) for (i in 0 until arr.length()) keys += arr.optString(i)
                    if (keys.isEmpty()) done(Res(false, "参数缺失：需要 keys 数组", CH_SYS))
                    else done(comboAct(keys))
                }
                "ui" -> {
                    if (prefs.gameCompat) { done(Res(false, "游戏兼容模式已停用界面文字读取", CH_SYS)); return }
                    val data = uiData()
                    if (data == null) done(Res(false, "读不到当前界面（窗口可能不可见）", CH_A11Y))
                    else done(Res(true, "已读取界面文字", CH_A11Y), data)
                }
                "find" -> {
                    if (prefs.gameCompat) { done(Res(false, "游戏兼容模式已停用界面文字读取", CH_SYS)); return }
                    val s = o.optString("s")
                    if (s.isEmpty()) { done(Res(false, "查找文字为空", CH_SYS)); return }
                    val (nodes, count) = findData(s)
                    done(Res(true, "找到 $count 个匹配", CH_A11Y),
                        JSONObject().put("count", count).put("nodes", nodes).put("matches", nodes))
                }
                "tapText" -> {
                    if (prefs.gameCompat) { done(Res(false, "游戏兼容模式已停用界面文字读取", CH_SYS)); return }
                    val s = o.optString("s")
                    if (s.isEmpty()) { done(Res(false, "查找文字为空", CH_SYS)); return }
                    tapTextAct(s) { r -> done(r) }
                }
                "waitText" -> {
                    if (prefs.gameCompat) { done(Res(false, "游戏兼容模式已停用界面文字读取", CH_SYS)); return }
                    val s = o.optString("s")
                    if (s.isEmpty()) { done(Res(false, "查找文字为空", CH_SYS)); return }
                    val timeout = o.optInt("timeoutMs", 10000).coerceIn(0, 30000)
                    bg.post {
                        val deadline = SystemClock.elapsedRealtime() + timeout
                        while (true) {
                            val count = findCount(s)
                            if (count > 0) {
                                val first = findData(s).first.optJSONObject(0)
                                done(Res(true, "已出现匹配文字", CH_A11Y),
                                    JSONObject().put("found", true).put("count", count)
                                        .put("node", first ?: JSONObject.NULL))
                                break
                            }
                            if (SystemClock.elapsedRealtime() >= deadline) {
                                done(Res(false, "等待超时，未出现匹配文字", CH_A11Y))
                                break
                            }
                            try { Thread.sleep(300) } catch (_: InterruptedException) {
                                done(Res(false, "等待已取消", CH_A11Y)); break
                            }
                        }
                    }
                }
                "scrollText" -> {
                    if (prefs.gameCompat) { done(Res(false, "游戏兼容模式已停用界面文字读取", CH_SYS)); return }
                    val s = o.optString("s")
                    if (s.isEmpty()) { done(Res(false, "查找文字为空", CH_SYS)); return }
                    val max = o.optInt("max", 10).coerceIn(1, 30)
                    bg.post {
                        var found = findCount(s) > 0
                        var tries = 0
                        while (!found && tries < max) {
                            tries++
                            val latch = CountDownLatch(1)
                            gesture10000(5000, 7500, 5000, 3000, 350, easeIn = false) { latch.countDown() }
                            latch.await(3, TimeUnit.SECONDS)
                            try { Thread.sleep(600) } catch (_: InterruptedException) { break }
                            found = findCount(s) > 0
                        }
                        if (found) {
                            val first = findData(s).first.optJSONObject(0)
                            done(Res(true, "已找到匹配文字（上滑 $tries 次）", CH_A11Y),
                                JSONObject().put("found", true).put("tries", tries)
                                    .put("node", first ?: JSONObject.NULL))
                        } else done(Res(false, "上滑 $max 次仍未找到匹配文字", CH_A11Y),
                            JSONObject().put("found", false).put("tries", tries))
                    }
                }
                "clipGet" -> main.post {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = cm.primaryClip
                        val text = if (clip != null && clip.itemCount > 0)
                            clip.getItemAt(0).coerceToText(this)?.toString() else null
                        if (text.isNullOrEmpty()) {
                            // Android 10+: background apps usually cannot read the clipboard
                            done(Res(false,
                                "读不到剪贴板：可能为空，或被系统限制后台读取（打开 vitRemote 界面后再试）",
                                CH_SYS))
                        } else {
                            done(Res(true, "已读取剪贴板", CH_SYS),
                                JSONObject().put("text", text))
                        }
                    } catch (e: Exception) {
                        done(Res(false, "读取剪贴板失败：${e.message ?: e.javaClass.simpleName}", CH_SYS))
                    }
                }
                "clipSet" -> {
                    val s = o.optString("s")
                    if (s.length > 100000) { done(Res(false, "文本太长（上限 100000 字）", CH_SYS)); return }
                    main.post {
                        try {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("vitRemote", s))
                            done(Res(true, "已写入手机剪贴板", CH_SYS))
                        } catch (e: Exception) {
                            done(Res(false, "写入剪贴板失败：${e.message ?: e.javaClass.simpleName}", CH_SYS))
                        }
                    }
                }
                "shot" -> {
                    if (Build.VERSION.SDK_INT < 30) {
                        done(Res(false, "全分辨率截图需要 Android 11+", CH_SYS)); return
                    }
                    requestFull(c) { ok, m -> done(Res(ok, m, CH_A11Y)) }
                }
                "rootShot" -> {
                    // Root screencap: full-res static frame for reading card
                    // faces, in parallel with the video stream (does not
                    // touch the encoder). Fixed template, app-owned path.
                    if (!rootActive()) {
                        done(Res(false, "Root 增强未开启，无法用 Root 截图", CH_SYS)); return
                    }
                    bg.post {
                        try {
                            val dir = getExternalFilesDir(null)
                                ?: throw IllegalStateException("无外部文件目录")
                            val f = java.io.File(dir, "vit_root_shot.png")
                            val path = f.absolutePath
                            require(path.matches(Regex("[A-Za-z0-9_./-]+"))) { "bad path" }
                            val (code, _) = RootShell.exec("screencap -p $path; chmod 644 $path", 15000)
                            val bmp = if (code == 0 && f.length() > 0)
                                android.graphics.BitmapFactory.decodeFile(path) else null
                            if (bmp == null) {
                                done(Res(false, "Root 截图失败（screencap 无输出）", CH_ROOT))
                            } else {
                                c.sendBin(jpeg(bmp, 92, 2))
                                Diag.log("capture", "Root 高清截图 ${bmp.width}x${bmp.height}")
                                bmp.recycle()
                                done(Res(true, "已收到 Root 高清截图", CH_ROOT))
                            }
                        } catch (e: Exception) {
                            done(Res(false, "Root 截图失败：${e.message ?: e.javaClass.simpleName}", CH_ROOT))
                        }
                    }
                }
                "audio" -> {
                    val on = o.optBoolean("on", false)
                    if (!on) {
                        c.audioOn = false
                        if (server?.clients?.none { it.audioOn } != false)
                            CaptureService.instance?.stopAudio()
                        done(Res(true, "声音传输已关闭", CH_SYS))
                    } else {
                        val cs = CaptureService.instance
                        if (cs == null) {
                            done(Res(false, "尚未开启屏幕采集，请先在手机上允许屏幕采集", CH_SYS))
                        } else {
                            val (ok, m) = cs.startAudio()
                            if (ok) c.audioOn = true
                            done(Res(ok, m, CH_SYS))
                        }
                    }
                }
                "streamSet" -> {
                    val (r, data) = streamSet(c, o)
                    done(r, data)
                }
                "gameCompat" -> {
                    val on = if (o.has("on")) o.optBoolean("on", prefs.gameCompat) else prefs.gameCompat
                    prefs.gameCompat = on
                    if (on) setCursorEnabled(false)
                    Diag.log("control", "游戏兼容模式" + if (on) "已开启（Root单笔输入/停控件树/隐光标）" else "已关闭")
                    done(Res(true, if (on) "游戏兼容已开启：点击走Root单笔输入，停用控件树与悬浮光标" else "游戏兼容已关闭", CH_SYS),
                        JSONObject().put("gameCompat", prefs.gameCompat).put("rootAvail", RootShell.available))
                    server?.clients?.forEach { if (it !== c) it.send(info(it)) }
                }
                "sendevent" -> {
                    val on = if (o.has("on")) o.optBoolean("on", prefs.useSendevent) else prefs.useSendevent
                    prefs.useSendevent = on
                    Diag.log("control", "sendevent直写触摸通道" + if (on) "已开启（event6 原始坐标=像素×16）" else "已关闭（用input命令）")
                    done(Res(true, if (on) "sendevent通道已开启" else "sendevent通道已关闭", CH_SYS),
                        JSONObject().put("sendevent", prefs.useSendevent))
                }
                "cursor" -> {
                    val show = if (o.has("show")) o.optBoolean("show", prefs.showCursor)
                        else prefs.showCursor
                    setCursorEnabled(show)
                    done(
                        Res(true, if (show) "悬浮光标已开启" else "悬浮光标已关闭", CH_SYS),
                        JSONObject()
                            .put("cursorOn", prefs.showCursor)
                            .put("cursorSize", prefs.cursorSize)
                            .put("cursorColor", prefs.cursorColor)
                    )
                    // Sync the switch state to any other connected page.
                    server?.clients?.forEach { if (it !== c) it.send(info(it)) }
                }
                "keyframe" -> done(sendKeyframe(c))
                "openUpload" -> {
                    val (ok, m) = Uploads.openLastApk(this)
                    done(Res(ok, m, CH_SYS))
                }
                "diag" -> done(Res(true, "已读取诊断日志", CH_SYS),
                    JSONObject().put("m", Diag.recent(80)).put("log", Diag.recent(80)).put("text", Diag.recent(80)))
                "info" -> done(Res(true, "已读取设备信息", CH_SYS), JSONObject(info(c)))
                else -> done(Res(false, "未知动作：$action", CH_SYS))
            }
        } catch (e: Exception) {
            Diag.logError("control", "J指令异常 动作=$action", e)
            done(Res(false, "操作失败：" + (e.message ?: e.javaClass.simpleName), CH_SYS))
        }
    }

    // ================= Actions =================

    private fun globalAct(a: String, legacyPower: Boolean): Res {
        // Power dialog vs power toggle: the legacy page's power button toggles
        // the screen; the JSON "global power" opens the system power menu.
        if (a == "power") {
            if (legacyPower) return powerToggle()
            if (performGlobalAction(GLOBAL_ACTION_POWER_DIALOG))
                return Res(true, "已打开电源菜单", CH_A11Y)
            if (rootActive() && RootShell.keyLong(26))
                return Res(true, "已打开电源菜单", CH_ROOT)
            return Res(false, "此设备不支持打开电源菜单", CH_A11Y)
        }
        if (a == "lock") return lockAct()
        if (a == "shot") {
            // Keep the floating cursor out of the saved screenshot too:
            // hide synchronously, restore shortly after the system takes it.
            hideCursorForShotSync()
            if (cursorHiddenForShot)
                main.postDelayed({ restoreCursorAfterShot() }, 1200)
            if (Build.VERSION.SDK_INT >= 28 && performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT))
                return Res(true, "已系统截图（保存在手机相册）", CH_A11Y)
            if (rootActive() && RootShell.key(120))
                return Res(true, "已系统截图（保存在手机相册）", CH_ROOT)
            return Res(false, "此设备不支持系统截图", CH_A11Y)
        }
        val id = when (a) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notif" -> GLOBAL_ACTION_NOTIFICATIONS
            "qs" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> -1
        }
        if (id < 0) return Res(false, "未知系统动作：$a", CH_SYS)
        val keyCode = when (a) { "back" -> 4; "home" -> 3; "recents" -> 187; else -> -1 }
        if (rootActive() && keyCode > 0 && RootShell.key(keyCode))
            return Res(true, "已执行", CH_ROOT)
        return if (performGlobalAction(id)) Res(true, "已执行", CH_A11Y)
        else Res(false, "此设备不支持该操作：$a", CH_A11Y)
    }

    private fun lockAct(): Res {
        if (!screenOn()) return Res(true, "屏幕已熄灭", CH_SYS)
        if (rootActive() && RootShell.key(26)) return Res(true, "已熄屏锁定", CH_ROOT)
        if (Build.VERSION.SDK_INT >= 28 && performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN))
            return Res(true, "已熄屏锁定", CH_A11Y)
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        if (dpm.isAdminActive(android.content.ComponentName(this, AdminReceiver::class.java))) {
            dpm.lockNow()
            return Res(true, "已熄屏锁定", CH_SYS)
        }
        performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        return Res(false, "先在 vitRemote 里开启「锁屏」权限才能熄屏", CH_SYS)
    }

    private fun wakeAct(): Res {
        if (screenOn()) return Res(true, "屏幕已亮", CH_SYS)
        if (rootActive() && RootShell.key(26)) {
            return Res(true, if (locked()) "已唤醒屏幕（锁屏状态，需在手机上解锁）" else "已唤醒屏幕", CH_ROOT)
        }
        wakeScreen()
        return Res(true, if (locked()) "已唤醒屏幕（锁屏状态，需在手机上解锁）" else "已唤醒屏幕", CH_SYS)
    }

    /** Short press of the power key: screen on => lock, screen off => wake. */
    private fun powerToggle(): Res = if (screenOn()) lockAct() else wakeAct()

    private fun volumeAct(a: String): Res {
        val keyCode = when (a) { "up" -> 24; "down" -> 25; "mute" -> 164; else -> -1 }
        if (keyCode < 0) return Res(false, "未知音量动作：$a", CH_SYS)
        if (rootActive() && RootShell.key(keyCode))
            return Res(true, "音量已调整", CH_ROOT)
        val dir = when (a) {
            "up" -> AudioManager.ADJUST_RAISE
            "down" -> AudioManager.ADJUST_LOWER
            else -> AudioManager.ADJUST_TOGGLE_MUTE
        }
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        return Res(true, "音量已调整", CH_SYS)
    }

    private fun keyAct(name: String): Res {
        when (name) {
            "back", "home", "recents", "notif", "qs", "lock", "shot" ->
                return globalAct(name, legacyPower = false)
            "power" -> return powerToggle()
            "volume-up" -> return volumeAct("up")
            "volume-down" -> return volumeAct("down")
            "mute" -> return volumeAct("mute")
            "enter" -> return enterAct()
            "backspace" -> return backspaceAct(1)
        }
        val code = when (name) {
            "tab" -> 61; "esc" -> 111; "delete" -> 112; "space" -> 62
            "left" -> 21; "right" -> 22; "up" -> 19; "down" -> 20
            "home-key" -> 122; "end" -> 123; "pageup" -> 92; "pagedown" -> 93
            else -> -1
        }
        if (code < 0) return Res(false, "未知按键：$name", CH_SYS)
        if (rootActive() && RootShell.key(code)) return Res(true, "已按键", CH_ROOT)
        // Accessibility equivalents for the common editing keys
        val n = focusedInput()
        if (n != null && n.isEditable) {
            when (name) {
                "space" -> return insertText(" ")
                "delete" -> return forwardDeleteAct()
                "left", "right", "home-key", "end" -> {
                    val len = currentText(n).length
                    val cur = n.textSelectionStart.takeIf { it in 0..len } ?: len
                    val target = when (name) {
                        "left" -> (cur - 1).coerceAtLeast(0)
                        "right" -> (cur + 1).coerceAtMost(len)
                        "home-key" -> 0
                        else -> len
                    }
                    if (setSelection(n, target, target)) {
                        typedSelStart = target; typedSelEnd = target
                        return Res(true, "已移动光标", CH_A11Y)
                    }
                }
            }
        }
        return Res(false, "此按键需要 Root 通道（无障碍无法注入该按键）", CH_A11Y)
    }

    private fun comboAct(keys: List<String>): Res {
        val norm = keys.map { it.lowercase().trim() }
        // Accessibility node actions cover the common editing combos without root
        val n = focusedInput()
        if (n != null && n.isEditable && norm.size == 2 && norm[0] in setOf("ctrl", "control")) {
            if (norm[1] == "a") {
                // No ACTION_SELECT_ALL constant: select the whole text instead
                val len = currentText(n).length
                if (setSelection(n, 0, len)) {
                    typedSelStart = 0; typedSelEnd = len
                    return Res(true, "已全选", CH_A11Y)
                }
            }
            val act = when (norm[1]) {
                "c" -> AccessibilityNodeInfo.ACTION_COPY
                "x" -> AccessibilityNodeInfo.ACTION_CUT
                "v" -> AccessibilityNodeInfo.ACTION_PASTE
                else -> -1
            }
            if (act > 0 && n.performAction(act)) {
                typedText = null
                return Res(true, "已执行组合键", CH_A11Y)
            }
        }
        val codes = norm.map { keyCodeOf(it) }
        if (codes.any { it < 0 }) return Res(false, "组合键里有不支持的按键", CH_SYS)
        if (!rootActive()) return Res(false, "组合键需要 Root 通道", CH_ROOT)
        return if (RootShell.keyCombo(codes)) Res(true, "已执行组合键", CH_ROOT)
        else Res(false, "组合键执行失败（系统可能不支持 keycombination）", CH_ROOT)
    }

    private fun keyCodeOf(name: String): Int = when (name) {
        "ctrl", "control" -> 113
        "shift" -> 59
        "alt" -> 57
        "meta", "win", "cmd" -> 117
        "enter" -> 66; "tab" -> 61; "esc", "escape" -> 111; "space" -> 62
        "backspace" -> 67; "delete", "del" -> 112
        "left" -> 21; "right" -> 22; "up" -> 19; "down" -> 20
        "home" -> 122; "end" -> 123; "pageup" -> 92; "pagedown" -> 93
        in "a".."z" -> 29 + (name[0] - 'a')
        in "0".."9" -> 7 + (name[0] - '0')
        else -> {
            val f = Regex("f(\\d{1,2})").matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
            if (f != null && f in 1..12) 130 + f else -1
        }
    }

    // ================= Text input =================

    private fun focusedInput(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun currentText(n: AccessibilityNodeInfo): String {
        val hint = Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
        return if (hint) "" else n.text?.toString() ?: ""
    }

    private fun setSelection(n: AccessibilityNodeInfo, start: Int, end: Int): Boolean =
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        })

    /** Base text + selection for an edit, preferring the fresh typing cache. */
    private fun editBase(n: AccessibilityNodeInfo): Triple<String, Int, Int> {
        val nodeText = currentText(n)
        val now = SystemClock.uptimeMillis()
        val cache = typedText?.takeIf { now - typedAt < 1500 }
        if (cache != null && cache != nodeText) {
            // Node state lags behind our last set; build on the cache
            return Triple(cache, typedSelStart.coerceIn(0, cache.length),
                typedSelEnd.coerceIn(0, cache.length))
        }
        var s = n.textSelectionStart
        var e = n.textSelectionEnd
        if (s < 0 || e < s || e > nodeText.length) { s = nodeText.length; e = nodeText.length }
        return Triple(nodeText, s, e)
    }

    private fun applyEdit(n: AccessibilityNodeInfo, next: String, cursor: Int): Boolean {
        val b = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
        }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return false
        typedText = next; typedSelStart = cursor; typedSelEnd = cursor
        typedAt = SystemClock.uptimeMillis()
        setSelection(n, cursor, cursor)
        return true
    }

    /**
     * Insert text at the cursor (replacing any selection). Accessibility
     * ACTION_SET_TEXT handles all punctuation/Chinese exactly; root
     * `input text` is the fallback for printable ASCII when there is no
     * editable node or the node refuses (e.g. password fields).
     */
    private fun insertText(s: String): Res {
        val n = focusedInput()
        if (n != null && n.isEditable && !n.isPassword) {
            val (cur, selS, selE) = editBase(n)
            val next = cur.substring(0, selS) + s + cur.substring(selE)
            if (applyEdit(n, next, selS + s.length))
                return Res(true, "已输入 ${s.length} 个字符", CH_A11Y)
        }
        if (rootActive() && RootShell.textAscii(s)) {
            typedText = null
            return Res(true, "已输入 ${s.length} 个字符", CH_ROOT)
        }
        return Res(false, when {
            n == null || !n.isEditable -> "先在手机上点一个输入框"
            n.isPassword -> "密码框不支持无障碍输入，且 Root 通道不可用或含非 ASCII 字符"
            else -> "无法向这个输入框打字"
        }, CH_A11Y)
    }

    private fun backspaceAct(count: Int): Res {
        val n = focusedInput()
        if (n != null && n.isEditable && !n.isPassword) {
            val (cur, selS, selE) = editBase(n)
            var start = selS
            var end = selE
            var left = count
            if (end > start) {
                left-- // deleting the selection counts as one
            } else {
                val del = minOf(left, cur.codePointCount(0, start))
                start = cur.offsetByCodePoints(start, -del)
                left = 0
            }
            if (left > 0 && start > 0) {
                val del = minOf(left, cur.codePointCount(0, start))
                start = cur.offsetByCodePoints(start, -del)
            }
            if (start == end) return Res(true, "光标前没有可删的字符", CH_A11Y)
            val next = cur.substring(0, start) + cur.substring(end)
            if (applyEdit(n, next, start)) return Res(true, "已删除", CH_A11Y)
        }
        if (rootActive() && RootShell.keyRepeat(67, count)) {
            typedText = null
            return Res(true, "已删除", CH_ROOT)
        }
        return Res(false, "先在手机上点一个输入框", CH_A11Y)
    }

    private fun forwardDeleteAct(): Res {
        val n = focusedInput()
        if (n == null || !n.isEditable || n.isPassword)
            return Res(false, "先在手机上点一个输入框", CH_A11Y)
        val (cur, selS, selE) = editBase(n)
        var end = selE
        if (end == selS && end < cur.length) end = cur.offsetByCodePoints(end, 1)
        if (end == selS) return Res(true, "光标后没有可删的字符", CH_A11Y)
        val next = cur.substring(0, selS) + cur.substring(end)
        return if (applyEdit(n, next, selS)) Res(true, "已删除", CH_A11Y)
        else Res(false, "无法向这个输入框打字", CH_A11Y)
    }

    private fun enterAct(): Res {
        if (rootActive() && RootShell.key(66)) {
            typedText = null
            return Res(true, "已回车", CH_ROOT)
        }
        val n = focusedInput() ?: return Res(false, "先在手机上点一个输入框", CH_A11Y)
        if (Build.VERSION.SDK_INT >= 30 &&
            n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
            typedText = null
            return Res(true, "已回车", CH_A11Y)
        }
        // Multi-line fields accept a literal newline
        val r = insertText("\n")
        return if (r.ok) Res(true, "已回车（插入换行）", r.ch)
        else Res(false, "回车失败：此输入框不支持，且 Root 通道不可用", CH_A11Y)
    }

    // ================= Gestures (accessibility) =================

    /** Interpolated points along a line in pixel space. */
    private fun interpPx(x1: Float, y1: Float, x2: Float, y2: Float, ms: Int, easeIn: Boolean)
            : List<Pair<Float, Float>> {
        val steps = (ms / 16).coerceIn(8, 120)
        return (0..steps).map { i ->
            val t = i.toFloat() / steps
            val f = if (easeIn) t * t else t
            (x1 + (x2 - x1) * f) to (y1 + (y2 - y1) * f)
        }
    }

    // ---- Gesture serialization ----
    // Android cancels the running accessibility gesture when a new one is
    // dispatched, so every queued gesture (J actions, legacy tap/swipe,
    // pinch, dragPath/multiTouch/hold) and the real-time d/m/u finger share
    // one serializer on the main thread: jobs run one at a time in arrival
    // order (a deferred real-time press keeps its place in the same order),
    // at most 16 jobs wait, and a job whose completion callback never
    // arrives is failed by a timeout so the queue cannot stick. Root-channel
    // input (tap/long/keys) bypasses this queue, as before.

    private class GestureJob(
        val seq: Long,
        val timeoutMs: Long,
        val start: ((Boolean) -> Unit) -> Unit,
        val cb: (Boolean) -> Unit
    )

    private val gestureQueue = ArrayDeque<GestureJob>()
    private var gestureRunning = false
    private var gestureSeq = 0L

    private fun enqueueGesture(
        timeoutMs: Long,
        start: ((Boolean) -> Unit) -> Unit,
        cb: (Boolean) -> Unit
    ) {
        // Inline on the main thread so arrival order (seq) is exact even
        // when a fallback swipe is enqueued from a touch handler.
        val task = Runnable {
            if (gestureQueue.size >= 16) {
                Diag.log("control", "手势队列已满（16），拒绝新手势")
                cb(false)
            } else {
                gestureQueue.addLast(GestureJob(++gestureSeq, timeoutMs, start, cb))
                pumpGestureQueue()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    /** Main thread only. Starts the next queued gesture or deferred press. */
    private fun pumpGestureQueue() {
        if (gestureRunning || gActive || gInFlight) return
        val job = gestureQueue.firstOrNull()
        val def = gDeferred.firstOrNull()
        if (def != null && (job == null || def.seq < job.seq)) {
            gDeferred.removeFirst()
            try {
                startDeferredTouch(def)
            } catch (e: Exception) {
                Diag.logError("control", "排队实时触摸启动异常", e)
                gActive = false; gInFlight = false
                pumpGestureQueue()
            }
            return
        }
        if (job == null) return
        gestureQueue.removeFirst()
        gestureRunning = true
        var finished = false
        var timeout: Runnable? = null
        fun finish(ok: Boolean, timedOut: Boolean = false) {
            if (finished) return
            finished = true
            timeout?.let { main.removeCallbacks(it) }
            gestureRunning = false
            if (timedOut) Diag.log("control", "手势完成回调超时，已释放手势队列")
            try { job.cb(ok) } catch (_: Exception) {}
            pumpGestureQueue()
        }
        val timeoutRunnable = Runnable { finish(false, timedOut = true) }
        timeout = timeoutRunnable
        main.postDelayed(timeoutRunnable, job.timeoutMs)
        try {
            job.start { ok -> main.post { finish(ok) } }
        } catch (e: Exception) {
            Diag.logError("control", "手势 dispatch 异常", e)
            finish(false)
        }
    }

    /**
     * Queue one GestureDescription built at dispatch time (so coordinates
     * use the screen size/orientation in effect when it actually runs).
     * The callback fires exactly once: completed, cancelled, dispatch
     * refused, queue full, or timeout (totalMs + 3 s).
     */
    private fun dispatchStrokesQueued(
        totalMs: Int,
        build: () -> List<GestureDescription.StrokeDescription>,
        cb: (Boolean) -> Unit
    ) {
        enqueueGesture(totalMs + 3000L, { finish ->
            val strokes = build()
            if (strokes.isEmpty()) {
                finish(false)
            } else {
                val builder = GestureDescription.Builder()
                for (st in strokes) builder.addStroke(st)
                val dispatched = dispatchGesture(builder.build(),
                    object : GestureResultCallback() {
                        override fun onCompleted(d: GestureDescription?) = finish(true)
                        override fun onCancelled(d: GestureDescription?) = finish(false)
                    }, main)
                if (!dispatched) finish(false)
            }
        }, cb)
    }

    private fun strokeOf(
        pointsPx: List<Pair<Float, Float>>, startMs: Int, ms: Int
    ): GestureDescription.StrokeDescription {
        val path = Path().apply {
            moveTo(pointsPx[0].first, pointsPx[0].second)
            for (i in 1 until pointsPx.size) lineTo(pointsPx[i].first, pointsPx[i].second)
            if (pointsPx.size == 1) lineTo(pointsPx[0].first, pointsPx[0].second)
        }
        return GestureDescription.StrokeDescription(
            path, startMs.toLong(), ms.coerceIn(1, 10000).toLong())
    }

    /** 0..10000 points -> pixels. X scales by width, Y by height, so
     *  landscape (width > height) maps correctly with no aspect assumption. */
    private fun pointsPx(pts: List<Pair<Int, Int>>): List<Pair<Float, Float>> {
        val sz = DeviceInfo.screenSize(this)
        return pts.map { (x, y) ->
            x.coerceIn(0, 10000) * (sz.x - 1) / 10000f to
                y.coerceIn(0, 10000) * (sz.y - 1) / 10000f
        }
    }

    /** Drop points closer than 8/10000 to the previous kept point (first and
     *  last always kept) so dense web-supplied paths stay light. */
    private fun thinPoints(pts: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (pts.size <= 2) return pts
        val out = ArrayList<Pair<Int, Int>>()
        out += pts.first()
        for (i in 1 until pts.size - 1) {
            val last = out.last()
            if (hypot((pts[i].first - last.first).toFloat(),
                    (pts[i].second - last.second).toFloat()) >= 8f) out += pts[i]
        }
        out += pts.last()
        return out
    }

    /** Parse [[x,y],...] (or [{"x":..,"y":..},...]); null if malformed. */
    private fun parsePoints(arr: JSONArray?): List<Pair<Int, Int>>? {
        if (arr == null) return null
        val out = ArrayList<Pair<Int, Int>>(arr.length())
        for (i in 0 until arr.length()) {
            val x: Double
            val y: Double
            when (val el = arr.opt(i)) {
                is JSONArray -> {
                    if (el.length() < 2) return null
                    x = el.optDouble(0, Double.NaN); y = el.optDouble(1, Double.NaN)
                }
                is JSONObject -> {
                    x = el.optDouble("x", Double.NaN); y = el.optDouble("y", Double.NaN)
                }
                else -> return null
            }
            if (x.isNaN() || y.isNaN() || x.isInfinite() || y.isInfinite()) return null
            out += x.roundToInt().coerceIn(0, 10000) to y.roundToInt().coerceIn(0, 10000)
        }
        return out
    }

    /** Single-finger multi-point path; the web supplies smoothing points. */
    private fun dragPathGesture(pts: List<Pair<Int, Int>>, ms: Int, cb: (Boolean) -> Unit) =
        dispatchStrokesQueued(ms, { listOf(strokeOf(pointsPx(thinPoints(pts)), 0, ms)) }, cb)

    /** Press and hold in place for a controlled duration (1..10000 ms). */
    private fun holdGesture(x: Int, y: Int, ms: Int, cb: (Boolean) -> Unit) =
        dispatchStrokesQueued(ms, { listOf(strokeOf(pointsPx(listOf(x to y)), 0, ms)) }, cb)

    /** 1..5 fingers in one GestureDescription; each finger is one stroke
     *  with startTime = its delay and duration = its ms. */
    private fun multiTouchGesture(
        fingers: List<Triple<List<Pair<Int, Int>>, Int, Int>>, cb: (Boolean) -> Unit
    ) {
        val total = fingers.maxOf { it.third + it.second }
        dispatchStrokesQueued(total, {
            fingers.map { (pts, ms, delay) -> strokeOf(pointsPx(thinPoints(pts)), delay, ms) }
        }, cb)
    }

    private fun gesturePx(points: List<Pair<Float, Float>>, ms: Int, cb: (Boolean) -> Unit) {
        if (points.isEmpty()) { cb(false); return }
        dispatchStrokesQueued(ms, { listOf(strokeOf(points, 0, ms)) }, cb)
    }

    /** Coordinates on a 0..10000 scale of the screen width/height. */
    private fun gesture10000(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int, easeIn: Boolean,
                             cb: (Boolean) -> Unit) {
        dispatchStrokesQueued(ms, {
            val sz = DeviceInfo.screenSize(this)
            fun fx(v: Int) = v.coerceIn(0, 10000) * (sz.x - 1) / 10000f
            fun fy(v: Int) = v.coerceIn(0, 10000) * (sz.y - 1) / 10000f
            listOf(strokeOf(interpPx(fx(x1), fy(y1), fx(x2), fy(y2), ms, easeIn), 0, ms))
        }, cb)
    }

    /** Two-finger pinch: both strokes in one GestureDescription. scale>1 opens, <1 closes. */
    private fun pinchGesture(x: Int, y: Int, scale: Double, ms: Int, cb: (Boolean) -> Unit) {
        dispatchStrokesQueued(ms, {
            val sz = DeviceInfo.screenSize(this)
            val cx = x.coerceIn(0, 10000) * (sz.x - 1) / 10000f
            val cy = y.coerceIn(0, 10000) * (sz.y - 1) / 10000f
            val base = minOf(sz.x, sz.y) * 0.18f
            val rStart = base
            val rEnd = (base * scale).toFloat().coerceIn(10f, minOf(sz.x, sz.y) * 0.49f)
            fun clampX(v: Float) = v.coerceIn(0f, (sz.x - 1).toFloat())
            val left = interpPx(clampX(cx - rStart), cy, clampX(cx - rEnd), cy, ms, false)
            val right = interpPx(clampX(cx + rStart), cy, clampX(cx + rEnd), cy, ms, false)
            listOf(strokeOf(left, 0, ms), strokeOf(right, 0, ms))
        }, cb)
    }

    // ================= UI tree (text / find / tap by text) =================
    // Traversal is capped in depth and count. Content goes to the requesting
    // client only; logs never record UI text or search terms.

    private fun nodeJson(n: AccessibilityNodeInfo): JSONObject {
        val sz = DeviceInfo.screenSize(this)
        val r = Rect().also { n.getBoundsInScreen(it) }
        fun pct(v: Int, max: Int): Double =
            ((v * 100.0 / max.coerceAtLeast(1)) * 10).roundToInt() / 10.0
        return JSONObject()
            .put("text", (n.text?.toString() ?: "").take(200))
            .put("desc", (n.contentDescription?.toString() ?: "").take(200))
            .put("cls", (n.className?.toString() ?: "").substringAfterLast('.'))
            .put("x", pct(r.left, sz.x)).put("y", pct(r.top, sz.y))
            .put("w", pct(r.width(), sz.x)).put("h", pct(r.height(), sz.y))
            .put("cx", pct(r.centerX(), sz.x)).put("cy", pct(r.centerY(), sz.y))
            .put("click", n.isClickable)
            .put("edit", n.isEditable)
            .put("scroll", n.isScrollable)
            .put("focus", n.isFocused)
            .put("enabled", n.isEnabled)
    }

    /**
     * Depth-first traversal with caps. [visit] returns true to keep the node
     * (caller then owns recycling it); other nodes are recycled here.
     */
    private fun traverse(visit: (AccessibilityNodeInfo) -> Boolean) {
        val root = rootInActiveWindow ?: return
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < 2500) {
            val (node, depth) = stack.removeLast()
            visited++
            val keep = try { visit(node) } catch (_: Exception) { false }
            if (depth < 40) {
                val children = ArrayList<AccessibilityNodeInfo>()
                for (i in 0 until node.childCount) node.getChild(i)?.let { children += it }
                for (i in children.indices.reversed()) stack.addLast(children[i] to depth + 1)
            }
            if (!keep) try { node.recycle() } catch (_: Exception) {}
        }
        while (stack.isNotEmpty()) {
            try { stack.removeLast().first.recycle() } catch (_: Exception) {}
        }
    }

    private fun uiData(): JSONObject? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString() ?: foregroundPkg
        val title = try { root.window?.title?.toString() ?: "" } catch (_: Throwable) { "" }
        try { root.recycle() } catch (_: Exception) {}
        val nodes = JSONArray()
        traverse { n ->
            val hasText = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()
            if ((hasText || n.isClickable || n.isEditable) && nodes.length() < 300) {
                nodes.put(nodeJson(n))
            }
            false
        }
        return JSONObject().put("pkg", pkg).put("title", title).put("nodes", nodes)
    }

    private fun matches(n: AccessibilityNodeInfo, s: String): Boolean =
        n.text?.toString()?.contains(s, ignoreCase = true) == true ||
            n.contentDescription?.toString()?.contains(s, ignoreCase = true) == true

    private fun findData(s: String): Pair<JSONArray, Int> {
        val nodes = JSONArray()
        var count = 0
        traverse { n ->
            if (matches(n, s)) {
                count++
                if (nodes.length() < 100) nodes.put(nodeJson(n))
            }
            false
        }
        return nodes to count
    }

    private fun findCount(s: String): Int {
        var count = 0
        traverse { n -> if (matches(n, s)) count++; false }
        return count
    }

    private fun tapTextAct(s: String, done: (Res) -> Unit) {
        var target: AccessibilityNodeInfo? = null
        traverse { n ->
            if (target == null && matches(n, s)) { target = n; true } else false
        }
        val node = target ?: run {
            done(Res(false, "当前界面没有匹配的文字", CH_A11Y)); return
        }
        try {
            // Prefer ACTION_CLICK on the node or its clickable ancestor
            var cur: AccessibilityNodeInfo? = node
            var hops = 0
            while (cur != null && hops < 10) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    done(Res(true, "已点击匹配文字", CH_A11Y))
                    if (cur !== node) try { cur.recycle() } catch (_: Exception) {}
                    return
                }
                val parent = cur.parent
                if (cur !== node) try { cur.recycle() } catch (_: Exception) {}
                cur = parent
                hops++
            }
            // Fall back to tapping the node's center
            val r = Rect().also { node.getBoundsInScreen(it) }
            val sz = DeviceInfo.screenSize(this)
            val cx = (r.centerX() * 10000 / sz.x.coerceAtLeast(1)).coerceIn(0, 10000)
            val cy = (r.centerY() * 10000 / sz.y.coerceAtLeast(1)).coerceIn(0, 10000)
            if (rootTap(cx, cy)) done(Res(true, "已点击匹配文字", CH_ROOT))
            else gesture10000(cx, cy, cx, cy, 40, easeIn = false) { ok ->
                done(if (ok) Res(true, "已点击匹配文字", CH_A11Y)
                else Res(false, "点击匹配文字失败（手势被取消）", CH_A11Y))
            }
        } finally {
            try { node.recycle() } catch (_: Exception) {}
        }
    }

    // ================= Custom stream settings =================
    // Persisted in Prefs (0 = automatic). With nothing customised the
    // stream follows the page's V preset exactly as in v1.0.2; once a
    // field is set (app UI or streamSet) it overrides that field of the
    // preset for every client, across reconnects. See the V handler for
    // how an explicit preset pick interacts with this.

    /** Effective stream parameters for one client. */
    private data class Eff(
        val w: Int, val h: Int, val boxW: Int, val boxH: Int,
        val kbps: Int, val fps: Int,
    )

    private fun effectiveFor(c: WebServer.Client): Eff {
        val sz = DeviceInfo.screenSize(this)
        if (c.streamOverride) {
            val fit = StreamMath.fit(c.baseWidth, 0, sz.x, sz.y, true)
            return Eff(fit.w, fit.h, c.baseWidth, 0, c.baseKbps, c.baseFps)
        }
        val cw = prefs.streamWidth
        val ch = prefs.streamHeight
        val boxW = if (cw > 0 || ch > 0) cw else c.baseWidth
        val boxH = if (cw > 0 || ch > 0) ch else 0
        val fit = if (boxW > 0 || boxH > 0)
            StreamMath.fit(boxW, boxH, sz.x, sz.y, prefs.aspectLock)
        else StreamMath.Size(0, 0)
        val fps = if (prefs.streamFps > 0) prefs.streamFps else c.baseFps
        val kbps = when {
            prefs.streamKbps > 0 -> prefs.streamKbps
            // Automatic bitrate: estimated from the custom size/rate. Only
            // once something is customised; otherwise the preset's kbps
            // stands, keeping the default behaviour unchanged.
            prefs.hasStreamCustom -> StreamMath.autoKbps(fit.w, fit.h, fps)
            else -> c.baseKbps
        }
        return Eff(fit.w, fit.h, boxW, boxH, kbps, fps)
    }

    private fun applyToClient(c: WebServer.Client): Eff {
        val eff = effectiveFor(c)
        c.liveWidth = eff.w
        c.liveHeight = eff.h
        c.boxWidth = eff.boxW
        c.boxHeight = eff.boxH
        c.kbps = eff.kbps
        c.fps = eff.fps
        return eff
    }

    /**
     * Apply the persisted custom stream settings to every connected client
     * right away: update their effective parameters, reconfigure the
     * encoder and request a keyframe, without dropping any connection.
     * Called by the app settings UI and by streamSet. Clients that are not
     * watching (hidden tab) get the new parameters but stay stopped.
     */
    fun applyStreamSettings() {
        if (!::prefs.isInitialized) return
        server?.clients?.forEach {
            it.streamOverride = false
            applyToClient(it)
        }
        updateCapture()
        CaptureService.instance?.requestKeyFrame()
        server?.clients?.forEach { it.send(info(it)) }
        // Second info once the encoder has reconfigured, so act* is fresh.
        bg.postDelayed({
            server?.clients?.forEach { it.send(info(it)) }
        }, 700)
        Diag.log("stream", "自定义画面设置已应用 盒子=${prefs.streamWidth}x${prefs.streamHeight} " +
            "fps=${prefs.streamFps} kbps=${prefs.streamKbps} 保持比例=${prefs.aspectLock} " +
            "客户端=${clientCount}")
    }

    /**
     * J action streamSet{width,height,fps,kbps}: a missing field or 0
     * leaves that item unchanged, except kbps=0 which selects the
     * automatic bitrate (estimated from the resolution). Values are
     * clamped to width/height 160..2560, fps 10..120, kbps 200..30000,
     * persisted, and applied to all clients immediately. The ack data
     * carries the actual effective values. Extra optional fields:
     * reset=true clears all custom settings back to the defaults,
     * aspectLock toggles ratio keeping.
     */
    private fun streamSet(c: WebServer.Client, o: JSONObject): Pair<Res, JSONObject> {
        val notes = ArrayList<String>()
        var clamped = false
        var changed = false

        if (o.optBoolean("reset", false)) {
            prefs.streamWidth = 0
            prefs.streamHeight = 0
            prefs.streamFps = 0
            prefs.streamKbps = 0
            changed = true
            notes += "已清除自定义，恢复默认（沿用网页画质档）"
        } else {
            fun field(name: String, min: Int, max: Int, label: String, apply: (Int) -> Unit) {
                if (!o.has(name)) return
                val v = o.optInt(name, 0)
                if (v == 0) return // 0 = leave unchanged
                val cv = v.coerceIn(min, max)
                if (cv != v) {
                    clamped = true
                    notes += "$label $v 已钳制为 $cv"
                }
                apply(cv)
                changed = true
            }
            field("width", StreamMath.MIN_SIDE, StreamMath.MAX_SIDE, "宽度") { prefs.streamWidth = it }
            field("height", StreamMath.MIN_SIDE, StreamMath.MAX_SIDE, "高度") { prefs.streamHeight = it }
            field("fps", StreamMath.MIN_FPS, StreamMath.MAX_FPS, "帧率") { prefs.streamFps = it }
            if (o.has("kbps")) {
                val v = o.optInt("kbps", 0)
                if (v == 0) {
                    prefs.streamKbps = 0
                    notes += "码率已设为自动（按分辨率估算）"
                } else {
                    val cv = v.coerceIn(StreamMath.MIN_KBPS, StreamMath.MAX_KBPS)
                    if (cv != v) {
                        clamped = true
                        notes += "码率 $v 已钳制为 $cv"
                    }
                    prefs.streamKbps = cv
                }
                changed = true
            }
            if (o.has("aspectLock")) {
                prefs.aspectLock = o.optBoolean("aspectLock", prefs.aspectLock)
                changed = true
            }
        }

        if (changed) applyStreamSettings()
        else applyToClient(c)

        // Actual effective values for this client. Before its first V (or
        // after a reset with no preset yet) fall back to the page's
        // automatic preset so the ack still reports concrete numbers.
        var eff = effectiveFor(c)
        if (eff.w <= 0) {
            val sz = DeviceInfo.screenSize(this)
            val fit = StreamMath.fit(480, 0, sz.x, sz.y, true)
            val fps = if (prefs.streamFps > 0) prefs.streamFps else 60
            val kbps = when {
                prefs.streamKbps > 0 -> prefs.streamKbps
                prefs.hasStreamCustom -> StreamMath.autoKbps(fit.w, fit.h, fps)
                else -> 1500
            }
            eff = Eff(fit.w, fit.h, 480, 0, kbps, fps)
            notes += "尚未开始观看，开始后按此生效"
        }
        var actFps = eff.fps
        val maxFps = CaptureService.maxFpsFor(eff.w, eff.h)
        if (maxFps > 0 && eff.fps > maxFps) {
            actFps = maxFps
            clamped = true
            notes += "编码器在 ${eff.w}x${eff.h} 最高支持 ${maxFps}fps，帧率实际为 ${maxFps}fps"
        }
        // Explain fit/alignment adjustments in m; count it as clamping
        // only when the panel/encoder cap shrank both sides (or the single
        // requested side), not for the normal ratio fit into the box.
        val boxW = prefs.streamWidth
        val boxH = prefs.streamHeight
        if ((boxW > 0 && eff.w != boxW) || (boxH > 0 && eff.h != boxH)) {
            if ((boxW > 0 && boxH > 0 && eff.w < boxW && eff.h < boxH) ||
                (boxW > 0 && boxH == 0 && eff.w < boxW) ||
                (boxH > 0 && boxW == 0 && eff.h < boxH)
            ) clamped = true
            notes += "按手机比例适配并对齐后实际 ${eff.w}x${eff.h}"
        }
        val m = buildString {
            append(if (changed) "画面已更新：" else "未指定要修改的项，当前画面：")
            append("${eff.w}x${eff.h} · ${actFps}fps · ${eff.kbps}kbps")
            if (notes.isNotEmpty()) append("（").append(notes.joinToString("；")).append("）")
        }
        val data = JSONObject()
            .put("width", eff.w)
            .put("height", eff.h)
            .put("fps", actFps)
            .put("kbps", eff.kbps)
            .put("clamped", clamped)
            .put("m", m)
            .put("setW", prefs.streamWidth)
            .put("setH", prefs.streamHeight)
            .put("setFps", prefs.streamFps)
            .put("setKbps", prefs.streamKbps)
            .put("aspectLock", prefs.aspectLock)
        return Res(true, m, CH_SYS) to data
    }

    // ================= Floating cursor =================
    // Accessibility overlay (TYPE_ACCESSIBILITY_OVERLAY, no draw-over-apps
    // permission needed), not touchable/focusable, so it never intercepts
    // input or adds control latency. It IS visible in the video stream
    // (that is the point: you can see where you are about to tap); the
    // full-screenshot action hides it temporarily instead. FLAG_SECURE
    // would exclude it from capture entirely, defeating the purpose, so
    // it is deliberately not used. Default off, as in v1.0.2.

    private var appliedCursorState = 0 // main thread only
    private var cursorAddFailed = false // main thread only

    private val cursorHideRunnable = Runnable { cursorView?.visibility = View.GONE }

    /** C:x,y,state from the page (0..10000; 0 move, 1 pressed,
     *  2 long-press/drag, 3 hide). No ack, no log; updates are coalesced
     *  onto the main thread, latest position wins. */
    private fun onCursor(arg: String) {
        if (!prefs.showCursor || prefs.gameCompat) return
        val p = arg.split(',')
        if (p.size < 2) return
        val x = p[0].trim().toIntOrNull() ?: return
        val y = p[1].trim().toIntOrNull() ?: return
        cursorX = x.coerceIn(0, 10000)
        cursorY = y.coerceIn(0, 10000)
        cursorState = (p.getOrNull(2)?.trim()?.toIntOrNull() ?: 0).coerceIn(0, 3)
        cursorSeen = true
        lastCursorAt = SystemClock.elapsedRealtime()
        if (cursorUpdatePending.compareAndSet(false, true)) {
            main.post {
                cursorUpdatePending.set(false)
                applyCursor()
            }
        }
    }

    /** Toggle from the app UI or the J cursor action; persisted. */
    fun setCursorEnabled(on: Boolean) {
        if (!::prefs.isInitialized) return
        prefs.showCursor = on
        Diag.log("cursor", "悬浮光标" + if (on) "已开启" else "已关闭")
        main.post {
            cursorAddFailed = false
            if (on) {
                if (!cursorSeen) { cursorX = 5000; cursorY = 5000 }
                cursorState = 0
                lastCursorAt = SystemClock.elapsedRealtime()
                applyCursor() // preview at last/centre position, auto-hides
            } else {
                removeCursorView()
            }
        }
    }

    /** Size/colour changed in the app: restyle the live overlay. */
    fun applyCursorSettings() {
        main.post {
            val v = cursorView ?: return@post
            syncCursorStyle(v)
            placeCursor()
            v.invalidate()
        }
    }

    private fun cursorDiameterPx(): Int =
        (prefs.cursorSize * resources.displayMetrics.density).toInt().coerceAtLeast(16)

    private fun syncCursorStyle(v: CursorView) {
        v.diameterPx = cursorDiameterPx()
        v.color = CURSOR_COLORS[prefs.cursorColor.coerceIn(0, CURSOR_COLORS.lastIndex)]
    }

    private fun ensureCursorView(): CursorView? {
        cursorView?.let { return it }
        if (cursorAddFailed) return null
        val v = CursorView(this)
        syncCursorStyle(v)
        val size = v.diameterPx * 2 // room for the press ripple
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        return try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(v, params)
            cursorView = v
            cursorParams = params
            v
        } catch (e: Throwable) {
            cursorAddFailed = true
            Diag.logError("cursor", "悬浮光标 overlay 添加失败", e)
            null
        }
    }

    /** Main thread: show/move/restyle the cursor from the latest C update. */
    private fun applyCursor() {
        if (!prefs.showCursor) { removeCursorView(); return }
        if (cursorState == 3) { hideCursorView(); return }
        val v = ensureCursorView() ?: return
        syncCursorStyle(v)
        v.state = cursorState
        if (cursorState == 1 && appliedCursorState != 1)
            v.rippleStartAt = SystemClock.elapsedRealtime()
        appliedCursorState = cursorState
        placeCursor()
        if (!cursorHiddenForShot) v.visibility = View.VISIBLE
        v.invalidate()
        scheduleCursorHide()
    }

    /** Position from percent coordinates against the current screen size,
     *  so landscape/rotation land in the right place. Main thread. */
    private fun placeCursor() {
        val v = cursorView ?: return
        val params = cursorParams ?: return
        val size = cursorDiameterPx() * 2
        val sz = DeviceInfo.screenSize(this)
        params.width = size
        params.height = size
        params.x = px(cursorX, sz.x) - size / 2
        params.y = px(cursorY, sz.y) - size / 2
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .updateViewLayout(v, params)
        } catch (_: Throwable) {}
    }

    private fun scheduleCursorHide() {
        main.removeCallbacks(cursorHideRunnable)
        main.postDelayed(cursorHideRunnable, 5000) // 5 s without updates
    }

    private fun hideCursorView() {
        main.removeCallbacks(cursorHideRunnable)
        cursorView?.visibility = View.GONE
    }

    private fun removeCursorView() {
        main.removeCallbacks(cursorHideRunnable)
        val v = cursorView ?: return
        cursorView = null
        cursorParams = null
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (_: Throwable) {}
    }

    /** Hide the cursor before a full screenshot (cap thread: waits briefly
     *  for the main thread so the hide lands before the shot is taken). */
    private fun hideCursorForShotSync() {
        if (!::prefs.isInitialized || !prefs.showCursor) return
        val latch = CountDownLatch(1)
        main.post {
            if (cursorView?.visibility == View.VISIBLE) {
                cursorHiddenForShot = true
                cursorView?.visibility = View.GONE
            }
            latch.countDown()
        }
        try { latch.await(300, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
    }

    private fun restoreCursorAfterShot() {
        if (!cursorHiddenForShot) return
        cursorHiddenForShot = false
        main.post {
            if (prefs.showCursor && clientCount > 0 &&
                SystemClock.elapsedRealtime() - lastCursorAt < 5000
            ) {
                cursorView?.visibility = View.VISIBLE
                scheduleCursorHide()
            }
        }
    }

    /** Semi-transparent ring + centre dot; pressed = ripple + grow,
     *  long-press/drag = bigger with a stronger fill. */
    private inner class CursorView(ctx: Context) : View(ctx) {
        var diameterPx = 84
        var color = CURSOR_COLORS[0]
        var state = 0
        var rippleStartAt = 0L
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f
            val scale = when (state) { 1 -> 1.2f; 2 -> 1.45f; else -> 1f }
            val r = diameterPx / 2f * scale

            if (rippleStartAt > 0) {
                val t = (SystemClock.elapsedRealtime() - rippleStartAt) / 300f
                if (t < 1f) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f * d
                    paint.color = color
                    paint.alpha = (180 * (1f - t)).toInt()
                    canvas.drawCircle(cx, cy, r + (width / 2f - r) * t, paint)
                    postInvalidateDelayed(16)
                } else rippleStartAt = 0
            }
            // Dark under-ring keeps a white cursor visible on light screens
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (if (state == 0) 3.5f else 4.5f) * d
            paint.color = Color.BLACK
            paint.alpha = 110
            canvas.drawCircle(cx, cy, r, paint)
            // Translucent fill
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.alpha = if (state == 2) 130 else 90
            canvas.drawCircle(cx, cy, r, paint)
            // Colour ring
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (if (state == 0) 2f else 3f) * d
            paint.color = color
            paint.alpha = 230
            canvas.drawCircle(cx, cy, r, paint)
            // Centre dot
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.alpha = 255
            canvas.drawCircle(cx, cy, maxOf(2f * d, r * 0.14f), paint)
            paint.color = color
            canvas.drawCircle(cx, cy, maxOf(1f * d, r * 0.07f), paint)
        }
    }

    // ================= Screen capture =================

    private fun jpegLive() = (CaptureService.instance == null || videoFailed) && liveClients().isNotEmpty()

    private fun liveClients() =
        server?.clients?.filter { it.watching && it.liveWidth > 0 } ?: emptyList()

    /** Called when MediaProjection starts or stops. */
    fun onCaptureChanged() {
        lastLive = null
        videoFailed = false
        if (CaptureService.instance == null) server?.clients?.forEach { it.audioOn = false }
        Diag.log("capture", "屏幕采集状态变化 已授权=${CaptureService.instance != null}")
        updateCapture()
        server?.clients?.forEach { it.send(info(it)) }
    }

    /** Pick the capture backend and the stream size from current viewers.
     *  One encoder serves everyone: the largest viewer wins, as before. */
    private fun updateCapture() {
        val best = liveClients().maxByOrNull {
            it.liveWidth.toLong() * maxOf(it.liveHeight, 1)
        }
        val cs = CaptureService.instance
        when {
            cs != null -> {
                cs.setStream(
                    best?.boxWidth ?: 0, best?.boxHeight ?: 0,
                    best?.kbps ?: 2000, best?.fps ?: 30,
                    prefs.aspectLock
                )
                // While video is broken the JPEG loop keeps the page alive
                if (videoFailed && best != null && Build.VERSION.SDK_INT >= 30) cap.post { capture() }
            }
            best == null -> {}
            else -> {
                if (!consentAsked) { consentAsked = true; askConsent() }
                if (Build.VERSION.SDK_INT >= 30) cap.post { capture() } // JPEG until video is allowed
            }
        }
    }

    @Volatile private var consentAsked = false
    @Volatile private var lastKeyReq = 0L

    fun broadcastConfig(msg: ByteArray) {
        liveClients().forEach { it.queueVideo(msg, false, true) }
    }

    fun broadcastVideo(msg: ByteArray, key: Boolean) {
        var need = false
        liveClients().forEach { if (!it.queueVideo(msg, key, false)) need = true }
        val now = SystemClock.uptimeMillis()
        if (need && now - lastKeyReq > 500) { lastKeyReq = now; CaptureService.instance?.requestKeyFrame() }
    }

    /** Opens the system screen-capture dialog on the phone (once per 15 s at most). */
    private fun askConsent() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastConsentAsk < 15000) return
        lastConsentAsk = now
        Diag.log("capture", "请求系统屏幕授权弹窗")
        notifyAll("ok", "请在手机上点「开始」允许屏幕采集")
        main.post {
            startActivity(Intent(this, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // ================= Real-time touch (Android 8+) =================
    // The finger is streamed as continued gesture segments: each segment covers
    // the points received while the previous one was running, so drags follow
    // the mouse live. Segment durations have a floor and follow distance/time
    // so slow horizontal drags scroll precisely instead of flinging.

    private var gActive = false
    private var gInFlight = false
    private var gUp = false
    private var gDispatchFailed = false
    private var gStartX = 0f
    private var gStartY = 0f
    private var gLastX = 0f
    private var gLastY = 0f
    private var gSegAt = 0L
    private var gDownAt = 0L
    private val gPending = ArrayList<Float>()
    private var gStroke: GestureDescription.StrokeDescription? = null

    // Segment id: callbacks/watchdogs from an older segment must never
    // clear the state of a newer one (that used to kill a fresh press when
    // a previous gesture was cancelled late).
    private var gSegId = 0

    /** A real-time press that arrived while a queued gesture (or the
     *  previous finger) was still running; its moves/up accumulate here
     *  and replay as soon as the serializer reaches it, in arrival order. */
    private class DeferredTouch(val seq: Long, val startX: Float, val startY: Float) {
        val pending = ArrayList<Float>()
        var up = false
    }

    private val gDeferred = ArrayDeque<DeferredTouch>()

    // While the finger is held still (slow drag pause, joystick hold) no
    // move points arrive, so periodically continue the stroke in place.
    // This keeps the continued gesture alive indefinitely instead of
    // relying on the system holding a willContinue stroke with no
    // continuation, and produces no movement (same start/end point).
    private val gKeepAlive = Runnable {
        if (Build.VERSION.SDK_INT >= 26 && gActive && !gUp && !gInFlight && !gDispatchFailed &&
            gPending.isEmpty() && gStroke != null) {
            val path = Path().apply { moveTo(gLastX, gLastY); lineTo(gLastX, gLastY) }
            try {
                dispatchStroke(gStroke!!.continueStroke(path, 0, 100, true),
                    isDown = false, segMs = 100)
            } catch (e: Exception) {
                Diag.logError("control", "实时触摸保持段异常", e)
            }
        }
    }

    private fun scheduleKeepAlive() {
        main.removeCallbacks(gKeepAlive)
        if (gActive && !gUp && !gDispatchFailed) main.postDelayed(gKeepAlive, 900)
    }

    private fun startTouch(px: Float, py: Float) {
        gActive = true; gUp = false; gDispatchFailed = false; gPending.clear()
        gStartX = px; gStartY = py; gLastX = px; gLastY = py
        gDownAt = SystemClock.uptimeMillis()
        val path = Path().apply { moveTo(px, py); lineTo(px, py) }
        dispatchStroke(GestureDescription.StrokeDescription(path, 0, 16, true),
            isDown = true, segMs = 16)
    }

    private fun startDeferredTouch(def: DeferredTouch) {
        startTouch(def.startX, def.startY)
        gPending.addAll(def.pending)
        gUp = def.up
        if (gDispatchFailed && gUp) {
            // Down dispatch was refused and the finger already lifted:
            // replay the whole press as one swipe ending at the up point.
            gActive = false
            val endX = if (def.pending.size >= 2) def.pending[def.pending.size - 2] else def.startX
            val endY = if (def.pending.size >= 2) def.pending[def.pending.size - 1] else def.startY
            fallbackSwipe(endX, endY)
            pumpGestureQueue()
        }
        // Otherwise the down segment's completion pumps pending/up.
    }

    /** Last client gone: lift the finger at its last point, drop queued presses. */
    private fun endTouchOnDisconnect() = main.post {
        gDeferred.clear()
        if (gActive && !gUp) {
            gUp = true
            main.removeCallbacks(gKeepAlive)
            if (gDispatchFailed) {
                gActive = false
                fallbackSwipe(gLastX, gLastY)
            } else if (!gInFlight) pump()
        }
        pumpGestureQueue()
    }

    // Game-compat real-time touch: buffer down/move/up and replay as ONE
    // root input swipe (or one accessibility stroke) on release, instead of
    // continued gesture segments, which some games/mini-programs treat as
    // synthetic-touch automation and exit on.
    private var cDownX = -1; private var cDownY = -1
    private var cLastX = -1; private var cLastY = -1
    private var cDownAt = 0L
    private var cFired = false
    private var cGen = 0

    /** Dispatch one compat tap/drag without waiting for it to land. */
    private fun compatFire(sx: Int, sy: Int, x: Int, y: Int, ms: Int, why: String) {
        val sz = DeviceInfo.screenSize(this)
        val lag = SystemClock.uptimeMillis() - cDownAt
        if (rootActive()) {
            val rot = (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay.rotation
            val ok = if (prefs.useSendevent)
                RootShell.sendeventSwipeAsync(px(sx, sz.x), px(sy, sz.y), px(x, sz.x), px(y, sz.y), ms, sz.x, sz.y, rot)
            else RootShell.swipeAsync(px(sx, sz.x), px(sy, sz.y), px(x, sz.x), px(y, sz.y), ms)
            Diag.log("control", "实时触摸(兼容) $why 坐标=$sx,$sy->$x,$y 时长=${ms}ms 通道=Root异步 " +
                "按下到发出=${lag}ms 排队=${if (ok) "成功" else "失败"}")
            if (ok) return
        }
        Diag.log("control", "实时触摸(兼容) $why 坐标=$sx,$sy->$x,$y 时长=${ms}ms 通道=无障碍单笔 按下到发出=${lag}ms")
        gesture10000(sx, sy, x, y, ms, easeIn = false) {}
    }

    private fun touchCompat(kind: Int, x0: Int, y0: Int) {
        val x = clampCompat(x0); val y = clampCompat(y0)
        when (kind) {
            0 -> {
                cDownX = x; cDownY = y; cLastX = x; cLastY = y
                cDownAt = SystemClock.uptimeMillis(); cFired = false
                val gen = ++cGen
                // Speculative tap: a press that has barely moved after 40 ms
                // is a tap (card selection), so fire it NOW instead of
                // waiting for release + replay — that wait was the lag that
                // made quick plays land a beat late. A real drag moves past
                // the threshold inside 40 ms and cancels this; its replay
                // still happens on release as one root swipe.
                main.postDelayed({
                    if (gen == cGen && cDownX >= 0 && !cFired &&
                        hypot((cLastX - cDownX).toFloat(), (cLastY - cDownY).toFloat()) < 120) {
                        cFired = true
                        val ms = 70 + (SystemClock.uptimeMillis() % 61).toInt()
                        compatFire(cDownX, cDownY, cDownX, cDownY, ms, "预判点击")
                    }
                }, 40)
            }
            1 -> if (cDownX >= 0) { cLastX = x; cLastY = y }
            2 -> {
                if (cDownX < 0) return
                val sx = cDownX; val sy = cDownY; cDownX = -1; cGen++
                if (cFired) return // speculative tap already landed
                val held = (SystemClock.uptimeMillis() - cDownAt).toInt()
                val dist = hypot((x - sx).toFloat(), (y - sy).toFloat())
                val ms = if (dist < 120) (70 + (SystemClock.uptimeMillis() % 61).toInt()).coerceAtLeast(minOf(held, 400))
                         else held.coerceIn(90, 3000)
                compatFire(sx, sy, x, y, ms, if (dist < 120) "快速点击" else "拖拽回放")
            }
        }
    }

    private fun touch(kind: Int, x: Int, y: Int) = main.post {
        if (prefs.gameCompat) { touchCompat(kind, x, y); return@post }
        if (Build.VERSION.SDK_INT < 26) return@post
        val sz = DeviceInfo.screenSize(this)
        val px = x.coerceIn(0, 10000) * (sz.x - 1) / 10000f
        val py = y.coerceIn(0, 10000) * (sz.y - 1) / 10000f
        if (kind == 0) {
            // Previous finger never lifted: end it at its last point first,
            // so the new press cannot cancel it mid-air.
            if (gActive && !gUp) {
                gUp = true
                main.removeCallbacks(gKeepAlive)
                if (gDispatchFailed) {
                    gActive = false
                    fallbackSwipe(gLastX, gLastY)
                } else if (!gInFlight) pump()
            }
            if (!gestureRunning && !gActive && !gInFlight &&
                gDeferred.isEmpty() && gestureQueue.isEmpty()) {
                startTouch(px, py)
            } else if (gDeferred.size < 4) {
                gDeferred.addLast(DeferredTouch(++gestureSeq, px, py))
                pumpGestureQueue()
            } else {
                Diag.log("control", "实时触摸排队已满（4），丢弃一次按下")
            }
        } else {
            // Moves/up belong to the newest press: a deferred one if any.
            val def = gDeferred.lastOrNull()
            if (def != null) {
                if (!def.up) {
                    // Bound memory while queued; the up point always lands.
                    if (def.pending.size < 4000 || kind == 2) {
                        def.pending.add(px); def.pending.add(py)
                    }
                    if (kind == 2) def.up = true
                }
                pumpGestureQueue()
                return@post
            }
            if (!gActive) return@post
            main.removeCallbacks(gKeepAlive)
            gPending.add(px); gPending.add(py)
            if (kind == 2) gUp = true
            if (gDispatchFailed) {
                if (gUp) { gActive = false; fallbackSwipe(px, py); pumpGestureQueue() }
                return@post
            }
            if (!gInFlight) pump()
        }
    }

    private fun pump() {
        if (Build.VERSION.SDK_INT < 26 || !gActive || gStroke == null) return
        if (gPending.isEmpty() && !gUp) { scheduleKeepAlive(); return }
        main.removeCallbacks(gKeepAlive)
        val path = Path().apply { moveTo(gLastX, gLastY) }
        var dist = 0f
        var prevX = gLastX; var prevY = gLastY
        var i = 0
        while (i < gPending.size) {
            path.lineTo(gPending[i], gPending[i + 1])
            dist += hypot(gPending[i] - prevX, gPending[i + 1] - prevY)
            prevX = gPending[i]; prevY = gPending[i + 1]
            i += 2
        }
        if (gPending.isEmpty()) path.lineTo(gLastX, gLastY)
        if (gPending.isNotEmpty()) {
            // The up point is the last pending point, so the finger lifts
            // exactly where the web released it.
            gLastX = gPending[gPending.size - 2]; gLastY = gPending[gPending.size - 1]
        }
        gPending.clear()
        val now = SystemClock.uptimeMillis()
        var dur = (now - gSegAt).coerceIn(16, 250)
        // Cap velocity (~4 px/ms) so fast mouse jumps do not become flings
        if (dist > 0) dur = maxOf(dur, (dist / 4).toLong().coerceIn(16, 300))
        // Final segment gets a floor duration: taps register, drags end gently
        if (gUp) dur = maxOf(dur, 70)
        val s = gStroke!!.continueStroke(path, 0, dur, !gUp)
        val wasUp = gUp
        if (gUp) gActive = false
        dispatchStroke(s, isDown = false, finalUp = wasUp, segMs = dur)
    }

    private fun dispatchStroke(
        s: GestureDescription.StrokeDescription,
        isDown: Boolean,
        finalUp: Boolean = false,
        segMs: Long
    ) {
        gStroke = s
        gInFlight = true
        gSegAt = SystemClock.uptimeMillis()
        val seg = ++gSegId
        val callback = object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                if (seg != gSegId) return // stale: watchdog already advanced
                gInFlight = false
                if (gActive) pump() else pumpGestureQueue()
            }
            override fun onCancelled(d: GestureDescription?) {
                if (seg != gSegId) return
                gInFlight = false
                main.removeCallbacks(gKeepAlive)
                if (gActive) Diag.log("control", "实时触摸手势被系统取消")
                gActive = false
                pumpGestureQueue()
            }
        }
        // Lost-callback watchdog: a segment runs at most segMs, so if no
        // callback arrives within segMs + 3 s, treat it as completed and
        // invalidate the late callback instead of wedging finger + queue.
        main.postDelayed({
            if (seg == gSegId && gInFlight) {
                Diag.log("control", "实时触摸段回调超时，按完成处理")
                gSegId++
                gInFlight = false
                if (gActive) pump() else pumpGestureQueue()
            }
        }, segMs + 3000)
        if (!dispatchGesture(GestureDescription.Builder().addStroke(s).build(), callback, main)) {
            gInFlight = false
            Diag.log("control", "实时触摸 dispatch 失败，回退单笔 swipe")
            if (isDown || !finalUp) {
                // Wait for the up point, then replay as one swipe
                gDispatchFailed = true
                main.removeCallbacks(gKeepAlive)
            } else {
                gActive = false
                fallbackSwipe(gLastX, gLastY)
                pumpGestureQueue()
            }
        }
    }

    /** Replay a failed real-time touch as a single interpolated swipe. */
    private fun fallbackSwipe(endX: Float, endY: Float) {
        val total = (SystemClock.uptimeMillis() - gDownAt).coerceIn(50, 2000).toInt()
        gesturePx(interpPx(gStartX, gStartY, endX, endY, total, easeIn = false), total) {}
    }

    fun broadcastLive(data: ByteArray) {
        lastLive = data
        val crc = CRC32().apply { update(data) }.value
        // Unchanged frame => send nothing
        liveClients().forEach { if (it.lastFrameCrc != crc) { it.lastFrameCrc = crc; it.sendBin(data) } }
    }

    /** Full-resolution screenshot (Android 11+); ack callback fires after the binary is sent. */
    private fun requestFull(c: WebServer.Client, cb: ((Boolean, String) -> Unit)?) {
        if (Build.VERSION.SDK_INT < 30) {
            if (cb != null) cb(false, "全分辨率截图需要 Android 11+")
            else err(c, "全分辨率截图需要 Android 11+")
            return
        }
        val waiter = ShotWaiter(c, cb)
        cap.post {
            if (fullWaiters.none { it.client === c && it.cb === cb }) fullWaiters.add(waiter)
            capture()
        }
        bg.postDelayed({
            cap.post {
                if (fullWaiters.remove(waiter)) {
                    Diag.log("capture", "截图等待超时")
                    if (fullWaiters.isEmpty()) restoreCursorAfterShot()
                    if (cb != null) cb(false, "截图超时，请重试")
                    else err(c, "截图超时，请重试")
                }
            }
        }, 10000)
    }

    private fun finishWaiters(ok: Boolean, msg: String, data: ByteArray?) {
        if (fullWaiters.isEmpty()) return
        val waiters = ArrayList(fullWaiters)
        fullWaiters.clear()
        for (w in waiters) {
            if (ok && data != null) w.client.sendBin(data)
            if (w.cb != null) w.cb.invoke(ok, msg)
            else if (!ok) err(w.client, msg)
        }
        restoreCursorAfterShot()
    }

    /** Accessibility screenshot loop (Android 11+, ~3 fps). Runs on the cap thread. */
    private fun capture() {
        if (capturing || Build.VERSION.SDK_INT < 30) return
        if (fullWaiters.isEmpty() && !jpegLive()) return
        capturing = true
        // A full screenshot must not contain the floating cursor (the live
        // JPEG/video view keeps it on purpose). Restored in finishWaiters.
        if (fullWaiters.isNotEmpty()) hideCursorForShotSync()
        takeScreenshot(Display.DEFAULT_DISPLAY, { cap.post(it) }, object : TakeScreenshotCallback {
            override fun onSuccess(res: ScreenshotResult) {
                try { processShot(res) } catch (_: Throwable) {}
                capturing = false
                if (jpegLive() || fullWaiters.isNotEmpty()) cap.postDelayed({ capture() }, 340)
            }

            override fun onFailure(code: Int) {
                capturing = false
                if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    cap.postDelayed({ capture() }, 150)
                } else {
                    Diag.log("capture", "无障碍截图失败 code=$code")
                    finishWaiters(false, "截图失败（代码 $code），该应用可能禁止截屏", null)
                    if (jpegLive()) cap.postDelayed({ capture() }, 1000)
                }
            }
        })
    }

    private fun processShot(res: ScreenshotResult) {
        val hb = res.hardwareBuffer
        val hw = Bitmap.wrapHardwareBuffer(hb, res.colorSpace)
        val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
        hb.close(); hw?.recycle()
        if (bmp == null) {
            finishWaiters(false, "截图处理失败，请重试", null)
            return
        }

        if (fullWaiters.isNotEmpty()) {
            finishWaiters(true, "截图已发送", jpeg(bmp, 88, 2))
        }
        val best = if (jpegLive()) liveClients().maxByOrNull {
            it.liveWidth.toLong() * maxOf(it.liveHeight, 1)
        } else null
        if (best != null && best.liveWidth > 0) {
            val tw = minOf(best.liveWidth, bmp.width)
            val th = if (best.liveHeight > 0) minOf(best.liveHeight, bmp.height)
                else bmp.height * tw / bmp.width
            val scaled = if (tw == bmp.width && th == bmp.height) bmp
            else Bitmap.createScaledBitmap(bmp, tw, th.coerceAtLeast(1), true)
            broadcastLive(jpeg(scaled, 55, 1))
            if (scaled !== bmp) scaled.recycle()
        }
        bmp.recycle()
    }
}
