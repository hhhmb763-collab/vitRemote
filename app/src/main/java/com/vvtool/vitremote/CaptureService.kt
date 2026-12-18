package com.vvtool.vitremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.Surface

/**
 * Streams the screen as H.264 video: MediaProjection -> VirtualDisplay -> hardware encoder
 * surface (zero copy, almost no CPU). A static screen produces (almost) no data, and the
 * display is torn down entirely when nobody is watching.
 */
class CaptureService : Service() {

    companion object {
        @Volatile var instance: CaptureService? = null
            private set

        fun start(ctx: Context, code: Int, data: Intent) {
            val i = Intent(ctx, CaptureService::class.java).putExtra("code", code).putExtra("data", data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CaptureService::class.java))
        }

        /** Message types (first byte of a binary WebSocket message). */
        const val MSG_CONFIG = 3 // [3][w:2][h:2][SPS+PPS annex-B]
        const val MSG_FRAME = 4  // [4][key:1][annex-B access unit]
    }

    private val thread = HandlerThread("vit-enc").apply { start() }
    private val h = Handler(thread.looper)

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null

    // Requested stream (all accessed on h)
    private var wantW = 0
    private var kbps = 2000
    private var fps = 30
    private var curKey = ""
    private var capturedW = 0
    private var capturedH = 0
    private var codecRetries = 0
    @Volatile var config: ByteArray? = null
        private set
    /** Average capture->encoded latency (ms) of recent frames. */
    @Volatile var encMs = 0f
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == 0) h.post { reconfigure() } } // rotation
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Diag.init(this)
        try { startForegroundCompat() } catch (e: Throwable) {
            Diag.logError("capture", "前台服务启动失败", e)
        }
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        Diag.log("capture", "收到屏幕授权结果 code=$code data=${data != null} 已有projection=${projection != null}")
        if (data == null || projection != null) return START_NOT_STICKY
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try { mpm.getMediaProjection(code, data) } catch (e: Throwable) {
            Diag.logError("capture", "getMediaProjection 失败", e); null
        }
        if (p == null) {
            RemoteService.instance?.notifyAll("err", "屏幕采集启动失败，请在手机上重新授权")
            stopSelf(); return START_NOT_STICKY
        }
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Diag.log("capture", "MediaProjection 已停止（系统收回授权）")
                h.post { releaseAll() }; stopSelf()
            }
            override fun onCapturedContentResize(width: Int, height: Int) {
                Diag.log("capture", "被捕获内容尺寸变化 ${width}x$height")
                h.post { capturedW = width; capturedH = height; reconfigure() }
            }
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                Diag.log("capture", "被捕获内容可见性=$isVisible")
                if (!isVisible) RemoteService.instance?.notifyAll("err", "被投屏的应用当前不可见，画面可能停住")
            }
        }, h)
        projection = p
        instance = this
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, h)
        Diag.log("capture", "MediaProjection 已就绪")
        RemoteService.instance?.onCaptureChanged()
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("cap", getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "cap")
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = b.setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("vitRemote")
            .setContentText(getString(R.string.notif_ready))
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    override fun onDestroy() {
        instance = null
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        h.post { releaseAll(); try { projection?.stop() } catch (_: Throwable) {}; projection = null }
        thread.quitSafely()
        RemoteService.instance?.onCaptureChanged()
        super.onDestroy()
    }

    /** width 0 stops the stream. */
    fun setStream(w: Int, kbps: Int, fps: Int) = h.post {
        wantW = w; this.kbps = kbps; this.fps = fps
        reconfigure()
    }

    fun requestKeyFrame() = h.post {
        try { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
    }

    /**
     * Stop the encoder but KEEP the VirtualDisplay: on Android 14+ one MediaProjection
     * token may call createVirtualDisplay() only once, so the display is created a
     * single time and reused (resize + setSurface) for every encoder/size change.
     */
    private fun stopCodec() {
        try { display?.setSurface(null) } catch (_: Throwable) {}
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { surface?.release() } catch (_: Throwable) {}
        surface = null
        config = null
        curKey = ""
    }

    private fun releaseAll() {
        stopCodec()
        try { display?.release() } catch (_: Throwable) {}
        display = null
        capturedW = 0; capturedH = 0
    }

    private fun failVideo(msg: String, e: Throwable?) {
        if (e != null) Diag.logError("capture", msg, e) else Diag.log("capture", msg)
        stopCodec()
        RemoteService.instance?.onVideoFailed("视频编码失败，已切换到截图画面，连接保持")
    }

    private fun reconfigure() {
        val p = projection ?: return
        if (wantW <= 0) { stopCodec(); return }
        var newCodec: MediaCodec? = null
        var newSurface: Surface? = null
        try {
            val sz = DeviceInfo.screenSize(this)
            val srcW = if (capturedW > 0) capturedW else sz.x
            val srcH = if (capturedH > 0) capturedH else sz.y
            // Encoders want multiples of 16
            val tw = (minOf(wantW, srcW) / 16 * 16).coerceAtLeast(160)
            val th = ((srcH.toLong() * tw / srcW).toInt() / 16 * 16).coerceAtLeast(160)
            val key = "$tw:$th:$kbps:$fps"
            if (key == curKey && codec != null) return
            if (codec != null && curKey.startsWith("$tw:$th:")) {
                try {
                    codec!!.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000) })
                    curKey = key
                    return
                } catch (e: Throwable) {
                    Diag.logError("encoder", "动态调整码率失败，改走重建编码器", e)
                }
            }
            Diag.log("encoder", "配置编码器 ${tw}x$th ${kbps}kbps ${fps}fps 源=${srcW}x$srcH 虚拟屏已存在=${display != null}")
            val c = createEncoder(tw, th); newCodec = c
            val s = c.createInputSurface(); newSurface = s
            val oldCodec = codec; val oldSurface = surface
            codec = c; surface = s; curKey = key; config = null
            c.start()
            val dpi = resources.displayMetrics.densityDpi
            val d = display
            if (d == null) {
                // The one and only createVirtualDisplay() for this projection token
                display = p.createVirtualDisplay(
                    "vitRemote", tw, th, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, h
                )
                Diag.log("capture", "虚拟屏已创建 ${tw}x$th dpi=$dpi")
            } else {
                d.resize(tw, th, dpi)
                d.setSurface(s)
                Diag.log("capture", "虚拟屏复用 resize=${tw}x$th 并切换编码器 surface")
            }
            // Old encoder goes away only after the display points at the new surface
            try { oldCodec?.stop() } catch (_: Throwable) {}
            try { oldCodec?.release() } catch (_: Throwable) {}
            try { oldSurface?.release() } catch (_: Throwable) {}
        } catch (e: Throwable) {
            // Never let an encoder/display failure crash the process or drop the socket
            if (newCodec != null && newCodec !== codec) {
                try { newCodec.stop() } catch (_: Throwable) {}
                try { newCodec.release() } catch (_: Throwable) {}
            }
            if (newSurface != null && newSurface !== surface) {
                try { newSurface.release() } catch (_: Throwable) {}
            }
            failVideo("编码器/虚拟屏配置失败", e)
        }
    }

    private fun createEncoder(w: Int, hh: Int): MediaCodec {
        fun fmt(profile: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, hh).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
            // Repeat the last frame every 40 ms while idle: tiny P-frames that push the newest image
            // through encoder/decoder pipelines immediately instead of waiting for the next change
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 40_000)
            if (Build.VERSION.SDK_INT >= 23) setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            if (Build.VERSION.SDK_INT >= 29) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
            if (profile) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                val sps = format.getByteBuffer("csd-0") ?: return
                val pps = format.getByteBuffer("csd-1") ?: return
                setConfig(w, hh, bytes(sps) + bytes(pps))
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (codec !== this@CaptureService.codec) return
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (isConfig) {
                            if (config == null) setConfig(w, hh, bytes(buf))
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val lat = (System.nanoTime() / 1000 - info.presentationTimeUs) / 1000f
                            if (lat in 0f..2000f) encMs = encMs * 0.9f + lat * 0.1f
                            val msg = ByteArray(2 + info.size)
                            msg[0] = MSG_FRAME.toByte(); msg[1] = if (key) 1 else 0
                            buf.get(msg, 2, info.size)
                            RemoteService.instance?.broadcastVideo(msg, key)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (_: Throwable) {}
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Diag.logError("encoder", "编码器 onError", e)
                h.post {
                    if (codec !== this@CaptureService.codec) return@post
                    stopCodec()
                    if (codecRetries < 2) {
                        codecRetries++
                        Diag.log("encoder", "编码器错误后第 $codecRetries 次重试（复用虚拟屏）")
                        h.postDelayed({ reconfigure() }, 500)
                    } else {
                        failVideo("编码器连续出错，停止重试", null)
                    }
                }
            }
        }, h)
        try {
            c.configure(fmt(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Throwable) {
            Diag.logError("encoder", "编码器 Baseline 配置失败，尝试默认配置", e)
            try {
                c.reset()
                c.configure(fmt(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e2: Throwable) {
                try { c.release() } catch (_: Throwable) {}
                throw e2
            }
        }
        return c
    }

    private fun bytes(b: java.nio.ByteBuffer): ByteArray {
        val d = b.duplicate()
        return ByteArray(d.remaining()).also { d.get(it) }
    }

    private fun setConfig(w: Int, hh: Int, raw: ByteArray) {
        val csd = SpsFix.annexB(raw)
        val msg = ByteArray(5 + csd.size)
        msg[0] = MSG_CONFIG.toByte()
        msg[1] = (w shr 8).toByte(); msg[2] = w.toByte()
        msg[3] = (hh shr 8).toByte(); msg[4] = hh.toByte()
        System.arraycopy(csd, 0, msg, 5, csd.size)
        config = msg
        codecRetries = 0
        Diag.log("encoder", "编码器配置就绪 ${w}x$hh")
        RemoteService.instance?.onVideoOk()
        RemoteService.instance?.broadcastConfig(msg)
    }
}
