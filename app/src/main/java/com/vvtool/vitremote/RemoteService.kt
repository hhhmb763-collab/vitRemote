package com.vvtool.vitremote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

class RemoteService : AccessibilityService(), WebServer.Listener {

    companion object {
        @Volatile var instance: RemoteService? = null
            private set
        @Volatile var lastError: String? = null

        /** First byte is the type: 1 = live frame, 2 = full screenshot. Rest is JPEG. */
        fun jpeg(b: Bitmap, q: Int, type: Int): ByteArray {
            val bo = ByteArrayOutputStream(64 * 1024)
            bo.write(type)
            b.compress(Bitmap.CompressFormat.JPEG, q, bo)
            return bo.toByteArray()
        }
    }

    private var server: WebServer? = null
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private val capThread = HandlerThread("vit-cap").apply { start() }
    private val cap = Handler(capThread.looper)

    // Typing state: the node's text can lag behind fast keystrokes, so build on what we last set
    private var typedText: String? = null
    private var typedAt = 0L
    @Volatile private var lastLive: ByteArray? = null
    @Volatile private var videoFailed = false
    private var lastConsentAsk = 0L
    private val startedAt = SystemClock.elapsedRealtime()

    // Accessibility screenshot loop state (only touched on the cap thread)
    private var capturing = false
    private val fullWaiters = ArrayList<WebServer.Client>()

    val running get() = server != null
    val clientCount get() = server?.clients?.size ?: 0

    override fun onServiceConnected() {
        Diag.init(this)
        // prefs is set below; root channel check happens after applyConfig
        instance = this
        prefs = Prefs(this)
        Diag.log("service", "无障碍服务已连接，Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
        applyConfig()
        if (prefs.rootEnabled) Thread {
            val ok = RootShell.check()
            Diag.log("控制", "输入通道=${if (ok) "root（实时拖拽仍走无障碍）" else "无障碍（root 不可用已回退）"}")
        }.start()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        stopServer()
        capThread.quitSafely()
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
            server = WebServer(prefs.port, prefs.pin, html, this).also { it.start() }
            lastError = null
            Diag.log("server", "网页服务器已启动 端口=${prefs.port} 地址=${Prefs.localIps().joinToString(",")} " +
                "PIN模式=${if (prefs.strongPin) "增强16位" else "6位数字"}")
        } catch (e: Exception) {
            server = null
            lastError = "端口 ${prefs.port} 打开失败（可能被占用）：${e.message}"
            Diag.logError("server", "网页服务器启动失败 端口=${prefs.port}", e)
            // The old instance may still hold the port for a moment => retry
            if (attempt < 5) main.postDelayed({ applyConfig(attempt + 1) }, 1000)
        }
    }

    private fun stopServer() {
        if (server != null) Diag.log("server", "网页服务器已停止")
        server?.stop()
        server = null
    }

    // ================= WebSocket =================

    override fun onOpen(c: WebServer.Client) {
        Diag.log("client", "网页客户端已连接 ${c.addr} 当前=${clientCount}")
        c.send(info())
    }

    override fun onClose(c: WebServer.Client, reason: String) {
        Diag.log("client", "网页客户端已断开 ${c.addr} 原因=$reason 当前=${clientCount}")
        cap.post { fullWaiters.remove(c) }
        updateCapture()
    }

    /** Video path failed: keep the socket, fall back to accessibility JPEG frames. */
    fun onVideoFailed(msg: String) {
        if (!videoFailed) {
            videoFailed = true
            Diag.log("capture", "切换到 JPEG 截图回退：$msg")
            notifyAll("err", msg)
            server?.clients?.forEach { it.send(info()) }
        }
        if (Build.VERSION.SDK_INT >= 30) cap.post { capture() }
    }

    fun onVideoOk() {
        if (videoFailed) {
            videoFailed = false
            Diag.log("capture", "视频编码恢复，退出 JPEG 回退")
            server?.clients?.forEach { it.send(info()) }
        }
    }

    override fun onText(c: WebServer.Client, msg: String) {
        if (msg.isEmpty()) return
        val arg = if (msg.length > 2) msg.substring(2) else ""
        try {
            if (msg[0] in "atlse") typedText = null // focus/content may change
            when (msg[0]) {
                'a' -> globalAct(c, arg)
                't' -> { val p = nums(arg); if (!rootTap(p[0], p[1])) gesture(p[0], p[1], p[0], p[1], 40) }
                'l' -> { val p = nums(arg); if (!rootSwipe(p[0], p[1], p[0], p[1], 700)) gesture(p[0], p[1], p[0], p[1], 700) }
                's' -> { val p = nums(arg); if (!rootSwipe(p[0], p[1], p[2], p[3], p.getOrElse(4) { 250 })) gesture(p[0], p[1], p[2], p[3], p.getOrElse(4) { 250 }) }
                'v' -> volume(arg)
                'x' -> { val s = msg.substring(2); if (!(rootActive() && RootShell.textAscii(s))) type(c) { it + s } }
                'b' -> if (rootActive()) RootShell.key(67) else type(c) { if (it.isEmpty()) it else it.substring(0, it.offsetByCodePoints(it.length, -1)) }
                'P' -> powerKey()
                'e' -> if (rootActive()) RootShell.key(66) else imeEnter(c)
                'i' -> c.send(info())
                'c' -> requestFull(c)
                'd' -> { val p = nums(arg); touch(0, p[0], p[1]) }
                'm' -> { val p = nums(arg); touch(1, p[0], p[1]) }
                'u' -> { val p = nums(arg); touch(2, p[0], p[1]) }
                'V' -> {
                    // V:width,kbps,fps  (width 0 = stop)
                    val p = arg.split(',').map { it.trim().toIntOrNull() ?: 0 }
                    val was = c.liveWidth
                    c.liveWidth = p.getOrElse(0) { 0 }.coerceIn(0, 1440)
                    c.kbps = p.getOrElse(1) { 2000 }.coerceIn(200, 20000)
                    c.fps = p.getOrElse(2) { 30 }.coerceIn(5, 60)
                    c.lastFrameCrc = 0
                    if (c.liveWidth > 0 && was == 0) {
                        consentAsked = false
                        val cs = CaptureService.instance
                        val cfg = cs?.config
                        if (cfg != null) { c.queueVideo(cfg, false, true); cs.requestKeyFrame() }
                        else lastLive?.let { c.sendBin(it) } // last JPEG frame for a static screen
                    }
                    updateCapture()
                }
                'p' -> c.send("{\"t\":\"pong\"}")
                'g' -> c.send(DeviceInfo.toJson(mapOf("t" to "diag", "m" to Diag.recent(80))))
            }
        } catch (e: Exception) {
            Diag.logError("control", "网页控制指令异常 类型=${msg.firstOrNull()}", e)
            err(c, "操作失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun nums(s: String) = s.split(',').map { it.trim().toInt() }

    private fun rootActive() = prefs.rootEnabled && RootShell.available

    private fun px(v: Int, max: Int) = (v.coerceIn(0, 10000) * (max - 1) / 10000f).toInt()

    private fun rootTap(x: Int, y: Int): Boolean {
        if (!rootActive()) return false
        val sz = DeviceInfo.screenSize(this)
        RootShell.tap(px(x, sz.x), px(y, sz.y)); return true
    }

    private fun rootSwipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean {
        if (!rootActive()) return false
        val sz = DeviceInfo.screenSize(this)
        RootShell.swipe(px(x1, sz.x), px(y1, sz.y), px(x2, sz.x), px(y2, sz.y), ms); return true
    }

    private fun err(c: WebServer.Client, m: String) = c.send(DeviceInfo.toJson(mapOf("t" to "err", "m" to m)))

    fun notifyAll(type: String, m: String) {
        val s = DeviceInfo.toJson(mapOf("t" to type, "m" to m))
        server?.clients?.forEach { it.send(s) }
    }

    private fun captureMode() = when {
        CaptureService.instance != null && !videoFailed -> "H.264 视频"
        CaptureService.instance != null -> "JPEG 截图（视频失败回退）"
        Build.VERSION.SDK_INT >= 30 -> "JPEG 截图（开启屏幕采集后为视频）"
        else -> "需要屏幕采集授权"
    }

    private fun info(): String {
        val sz = DeviceInfo.screenSize(this)
        return DeviceInfo.json(
            this, mapOf(
                "clients" to clientCount,
                "svcUptime" to (SystemClock.elapsedRealtime() - startedAt) / 1000,
                "capture" to captureMode(),
                "video" to (CaptureService.instance != null && !videoFailed),
                "encMs" to (CaptureService.instance?.encMs?.toInt() ?: 0),
                "touch" to (Build.VERSION.SDK_INT >= 26),
                "w" to sz.x, "h" to sz.y,
                "ver" to (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "" })
            )
        )
    }

    // ================= Actions =================

    private fun globalAct(c: WebServer.Client, a: String) {
        val id = when (a) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notif" -> GLOBAL_ACTION_NOTIFICATIONS
            "qs" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            "lock" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else -1
            "shot" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT else -1
            else -> -1
        }
        val keyCode = when (a) {
            "back" -> 4; "home" -> 3; "recents" -> 187; "power" -> 26; else -> -1
        }
        if (rootActive() && keyCode > 0) { RootShell.key(keyCode); return }
        if (id < 0 || !performGlobalAction(id)) err(c, "此设备不支持该操作：$a")
    }

    /** Coordinates are on a 0..10000 scale of the screen width/height. */
    private fun gesture(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) {
        val sz = DeviceInfo.screenSize(this)
        fun fx(v: Int) = (v.coerceIn(0, 10000) * (sz.x - 1) / 10000f)
        fun fy(v: Int) = (v.coerceIn(0, 10000) * (sz.y - 1) / 10000f)
        val path = Path().apply { moveTo(fx(x1), fy(y1)); lineTo(fx(x2), fy(y2)) }
        val stroke = GestureDescription.StrokeDescription(path, 0, ms.coerceIn(1, 5000).toLong())
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun volume(a: String) {
        if (rootActive()) {
            RootShell.key(when (a) { "up" -> 24; "down" -> 25; else -> 164 }); return
        }
        val dir = when (a) {
            "up" -> AudioManager.ADJUST_RAISE
            "down" -> AudioManager.ADJUST_LOWER
            "mute" -> AudioManager.ADJUST_TOGGLE_MUTE
            else -> return
        }
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    private fun focusedInput(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun type(c: WebServer.Client, edit: (String) -> String) {
        val n = focusedInput()
        if (n == null || !n.isEditable) return err(c, "先在手机上点一个输入框")
        val hint = Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
        val now = SystemClock.uptimeMillis()
        val cur = typedText?.takeIf { now - typedAt < 1500 } ?: if (hint) "" else n.text?.toString() ?: ""
        val next = edit(cur)
        val b = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
        }
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) {
            typedText = next; typedAt = now
            if (Build.VERSION.SDK_INT >= 18) {
                n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length)
                })
            }
        } else err(c, "无法向这个输入框打字")
    }

    /** Short press of the power key: screen on => lock, screen off => wake. */
    @Suppress("DEPRECATION")
    private fun powerKey() {
        if (rootActive()) { RootShell.key(26); return }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive) {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            when {
                Build.VERSION.SDK_INT >= 28 -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                dpm.isAdminActive(android.content.ComponentName(this, AdminReceiver::class.java)) -> dpm.lockNow()
                else -> {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                    notifyAll("err", "先在 vitRemote 里开启「锁屏」权限才能熄屏")
                }
            }
        } else {
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "vit:wake")
                .acquire(1000)
        }
    }

    private fun imeEnter(c: WebServer.Client) {
        val n = focusedInput() ?: return err(c, "先在手机上点一个输入框")
        if (Build.VERSION.SDK_INT >= 30) {
            n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else err(c, "回车键需要 Android 11+")
    }

    // ================= Screen capture =================

    private fun jpegLive() = (CaptureService.instance == null || videoFailed) && liveClients().isNotEmpty()

    private fun liveClients() = server?.clients?.filter { it.liveWidth > 0 } ?: emptyList()

    /** Called when MediaProjection starts or stops. */
    fun onCaptureChanged() {
        lastLive = null
        videoFailed = false
        Diag.log("capture", "屏幕采集状态变化 已授权=${CaptureService.instance != null}")
        updateCapture()
        server?.clients?.forEach { it.send(info()) }
    }

    /** Pick the capture backend and the stream size from current viewers. */
    private fun updateCapture() {
        val best = liveClients().maxByOrNull { it.liveWidth }
        val cs = CaptureService.instance
        when {
            cs != null -> {
                cs.setStream(best?.liveWidth ?: 0, best?.kbps ?: 2000, best?.fps ?: 30)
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
    // The finger is streamed as continued gesture segments: each segment covers the points
    // received while the previous one was running, so drags follow the mouse live.

    private var gActive = false
    private var gInFlight = false
    private var gUp = false
    private var gLastX = 0f
    private var gLastY = 0f
    private var gSegAt = 0L
    private val gPending = ArrayList<Float>()
    private var gStroke: GestureDescription.StrokeDescription? = null

    private val gCallback = object : GestureResultCallback() {
        override fun onCompleted(d: GestureDescription?) { gInFlight = false; pump() }
        override fun onCancelled(d: GestureDescription?) { gInFlight = false; gActive = false }
    }

    private fun touch(kind: Int, x: Int, y: Int) = main.post {
        if (Build.VERSION.SDK_INT < 26) return@post
        val sz = DeviceInfo.screenSize(this)
        val px = x.coerceIn(0, 10000) * (sz.x - 1) / 10000f
        val py = y.coerceIn(0, 10000) * (sz.y - 1) / 10000f
        if (kind == 0) {
            gActive = true; gUp = false; gPending.clear()
            gLastX = px; gLastY = py
            val path = Path().apply { moveTo(px, py); lineTo(px, py) }
            dispatchStroke(GestureDescription.StrokeDescription(path, 0, 1, true))
        } else {
            if (!gActive) return@post
            gPending.add(px); gPending.add(py)
            if (kind == 2) gUp = true
            if (!gInFlight) pump()
        }
    }

    private fun pump() {
        if (Build.VERSION.SDK_INT < 26 || !gActive || (gPending.isEmpty() && !gUp)) return
        val path = Path().apply { moveTo(gLastX, gLastY) }
        if (gPending.isEmpty()) path.lineTo(gLastX, gLastY)
        var i = 0
        while (i < gPending.size) { path.lineTo(gPending[i], gPending[i + 1]); i += 2 }
        if (gPending.isNotEmpty()) { gLastX = gPending[gPending.size - 2]; gLastY = gPending[gPending.size - 1] }
        gPending.clear()
        val dur = (SystemClock.uptimeMillis() - gSegAt).coerceIn(8, 200)
        val s = gStroke!!.continueStroke(path, 0, dur, !gUp)
        if (gUp) gActive = false
        dispatchStroke(s)
    }

    private fun dispatchStroke(s: GestureDescription.StrokeDescription) {
        gStroke = s
        gInFlight = true
        gSegAt = SystemClock.uptimeMillis()
        if (!dispatchGesture(GestureDescription.Builder().addStroke(s).build(), gCallback, main)) {
            gInFlight = false; gActive = false
        }
    }

    fun broadcastLive(data: ByteArray) {
        lastLive = data
        val crc = CRC32().apply { update(data) }.value
        // Unchanged frame => send nothing
        liveClients().forEach { if (it.lastFrameCrc != crc) { it.lastFrameCrc = crc; it.sendBin(data) } }
    }

    /** Full-resolution screenshot (Android 11+). Older versions save the video frame in the browser. */
    private fun requestFull(c: WebServer.Client) {
        if (Build.VERSION.SDK_INT >= 30) cap.post { if (c !in fullWaiters) fullWaiters.add(c); capture() }
        else err(c, "全分辨率截图需要 Android 11+")
    }

    /** Accessibility screenshot loop (Android 11+, ~3 fps). Runs on the cap thread. */
    private fun capture() {
        if (capturing || Build.VERSION.SDK_INT < 30) return
        if (fullWaiters.isEmpty() && !jpegLive()) return
        capturing = true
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
                    fullWaiters.forEach { err(it, "截图失败（代码 $code），该应用可能禁止截屏") }
                    fullWaiters.clear()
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
        if (bmp == null) return

        if (fullWaiters.isNotEmpty()) {
            val data = jpeg(bmp, 88, 2)
            fullWaiters.forEach { it.sendBin(data) }
            fullWaiters.clear()
        }
        val w = if (jpegLive()) liveClients().maxOf { it.liveWidth } else 0
        if (w > 0) {
            val tw = minOf(w, bmp.width)
            val scaled = if (tw == bmp.width) bmp
            else Bitmap.createScaledBitmap(bmp, tw, bmp.height * tw / bmp.width, true)
            broadcastLive(jpeg(scaled, 55, 1))
            if (scaled !== bmp) scaled.recycle()
        }
        bmp.recycle()
    }
}
