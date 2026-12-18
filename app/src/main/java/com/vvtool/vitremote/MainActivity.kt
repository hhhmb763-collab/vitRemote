package com.vvtool.vitremote

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var swCapture: MaterialSwitch
    private lateinit var btnA11y: MaterialButton
    private lateinit var btnLocalNet: MaterialButton
    private lateinit var btnBattery: MaterialButton
    private lateinit var btnAdmin: MaterialButton
    private lateinit var btnAudio: MaterialButton
    private lateinit var tvUpdateState: TextView
    private lateinit var btnCheckUpdate: MaterialButton
    private lateinit var btnDownloadUpdate: MaterialButton
    private lateinit var btnCancelDownload: MaterialButton
    private lateinit var progressUpdate: ProgressBar
    private lateinit var tvUpdateProgress: TextView
    private var pendingInstallFile: File? = null
    private var downloadCancel: AtomicBoolean? = null
    private var downloading = false
    private var streamUiUpdating = false // programmatic sync, not a user edit
    private var sliderDragging = false
    private val admin by lazy { ComponentName(this, AdminReceiver::class.java) }
    private val dpm by lazy { getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager }
    private lateinit var info: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 2000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        Diag.init(this)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom); ins
        }

        info = findViewById(R.id.info)
        btnA11y = findViewById(R.id.btnA11y)
        btnA11y.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

        // Android 17: accepting LAN connections needs ACCESS_LOCAL_NETWORK (API 37+)
        btnLocalNet = findViewById(R.id.btnLocalNet)
        findViewById<View>(R.id.rowLocalNet).visibility =
            if (Build.VERSION.SDK_INT >= 37) View.VISIBLE else View.GONE
        btnLocalNet.setOnClickListener { requestRuntimePermissions() }

        btnBattery = findViewById(R.id.btnBattery)
        btnBattery.setOnClickListener { requestBattery() }

        // Android 9+ locks through accessibility; older versions need device admin
        btnAdmin = findViewById(R.id.btnAdmin)
        findViewById<View>(R.id.rowAdmin).visibility = if (Build.VERSION.SDK_INT >= 28) View.GONE else View.VISIBLE
        btnAdmin.setOnClickListener {
            startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_explanation)))
        }

        swCapture = findViewById(R.id.swCapture)
        swCapture.setOnClickListener {
            if (swCapture.isChecked) startActivity(Intent(this, ProjectionActivity::class.java))
            else CaptureService.stop(this)
        }

        // RECORD_AUDIO is required by the system for playback-audio capture
        btnAudio = findViewById(R.id.btnAudio)
        btnAudio.setOnClickListener {
            requestPermissions(arrayOf("android.permission.RECORD_AUDIO"), REQ_PERMISSIONS)
        }

        findViewById<MaterialSwitch>(R.id.swServer).apply {
            isChecked = prefs.enabled
            setOnCheckedChangeListener { _, on -> prefs.enabled = on; restart() }
        }
        findViewById<MaterialButton>(R.id.btnPin).setOnClickListener { prefs.newPin(); restart() }

        // Strong PIN for tunnel/public access; simple 6-digit PIN stays for LAN.
        // Both are stored separately, switching modes keeps each mode's PIN.
        val swStrongPin = findViewById<MaterialSwitch>(R.id.swStrongPin)
        swStrongPin.isChecked = prefs.strongPin
        swStrongPin.setOnCheckedChangeListener { _, on ->
            prefs.strongPin = on
            Diag.log("perm", "增强 PIN " + if (on) "已开（16 位）" else "已关（6 位数字）")
            restart()
        }

        findViewById<TextView>(R.id.pin).setOnClickListener {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("pin", prefs.displayPin))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }

        findViewById<TextView>(R.id.url).setOnClickListener {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("url", urls().firstOrNull() ?: ""))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }

        val port = findViewById<EditText>(R.id.port)
        port.setText(prefs.port.toString())
        port.setOnEditorActionListener { v, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) { savePort(v as EditText); v.clearFocus() }
            false
        }
        port.setOnFocusChangeListener { v, has -> if (!has) savePort(v as EditText) }

        // Screen / timer settings apply live, without restarting the server
        findViewById<MaterialSwitch>(R.id.swWake).apply {
            isChecked = prefs.wakeOnConnect
            setOnCheckedChangeListener { _, on ->
                prefs.wakeOnConnect = on
                RemoteService.instance?.onSettingsChanged()
            }
        }
        findViewById<MaterialSwitch>(R.id.swKeep).apply {
            isChecked = prefs.keepScreenOn
            setOnCheckedChangeListener { _, on ->
                prefs.keepScreenOn = on
                RemoteService.instance?.onSettingsChanged()
            }
        }
        val idleMin = findViewById<EditText>(R.id.idleMin)
        idleMin.setText(prefs.idleMin.toString())
        idleMin.setOnEditorActionListener { v, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) {
                saveMinutes(v as EditText, { prefs.idleMin = it }, { prefs.idleMin }); v.clearFocus()
            }
            false
        }
        idleMin.setOnFocusChangeListener { v, has ->
            if (!has) saveMinutes(v as EditText, { prefs.idleMin = it }, { prefs.idleMin })
        }
        val autoOffMin = findViewById<EditText>(R.id.autoOffMin)
        autoOffMin.setText(prefs.autoOffMin.toString())
        autoOffMin.setOnEditorActionListener { v, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) {
                saveMinutes(v as EditText, { prefs.autoOffMin = it }, { prefs.autoOffMin }); v.clearFocus()
            }
            false
        }
        autoOffMin.setOnFocusChangeListener { v, has ->
            if (!has) saveMinutes(v as EditText, { prefs.autoOffMin = it }, { prefs.autoOffMin })
        }

        setupStreamUi()

        // ---- In-app update ----
        tvUpdateState = findViewById(R.id.tvUpdateState)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnDownloadUpdate = findViewById(R.id.btnDownloadUpdate)
        btnCancelDownload = findViewById(R.id.btnCancelDownload)
        progressUpdate = findViewById(R.id.progressUpdate)
        tvUpdateProgress = findViewById(R.id.tvUpdateProgress)
        tvUpdateState.text = getString(R.string.update_current, Updater.currentVersion(this))
        findViewById<MaterialSwitch>(R.id.swAutoUpdate).apply {
            isChecked = prefs.autoUpdate
            setOnCheckedChangeListener { _, on ->
                prefs.autoUpdate = on
                if (on) checkUpdate(manual = false)
            }
        }
        btnCheckUpdate.setOnClickListener { checkUpdate(manual = true) }
        btnDownloadUpdate.setOnClickListener {
            val pending = pendingInstallFile
            if (pending != null && pending.isFile) tryInstall(pending)
            else Updater.last?.let { startDownload(it) }
        }
        btnCancelDownload.setOnClickListener { downloadCancel?.set(true) }
        // A check may already have finished in the background (service start)
        Updater.last?.let { if (it.hasUpdate) showUpdateAvailable(it) }

        val swRoot = findViewById<MaterialSwitch>(R.id.swRoot)
        val rootState = findViewById<TextView>(R.id.rootState)
        swRoot.isChecked = prefs.rootEnabled
        rootState.text = getString(if (prefs.rootEnabled) R.string.root_granted else R.string.root_off)
        swRoot.setOnCheckedChangeListener { _, on ->
            if (!on) {
                prefs.rootEnabled = false
                RootShell.close()
                rootState.text = getString(R.string.root_off)
                Diag.log("权限", "Root 增强已关（只停用 root 输入通道，不撤销已授权限）")
                refresh()
                return@setOnCheckedChangeListener
            }
            rootState.text = getString(R.string.root_working)
            swRoot.isEnabled = false
            Thread {
                val results = RootShell.grantAll(this)
                val rootOk = results.firstOrNull()?.let { it.first != "root" || it.second } ?: false
                val allOk = results.all { it.second }
                runOnUiThread {
                    swRoot.isEnabled = true
                    prefs.rootEnabled = rootOk
                    swRoot.isChecked = rootOk
                    rootState.text = getString(when {
                        !rootOk -> R.string.root_none
                        allOk -> R.string.root_granted
                        else -> R.string.root_denied
                    })
                    val failed = results.filter { !it.second }.map { it.first }
                    Toast.makeText(this,
                        if (failed.isEmpty()) getString(R.string.root_granted)
                        else "失败：" + failed.joinToString("、"),
                        Toast.LENGTH_LONG).show()
                    Diag.log("权限", "Root 增强开启结果 root=$rootOk 失败项=${failed.joinToString(",")}")
                    restart(); refresh()
                }
            }.start()
        }

        findViewById<MaterialButton>(R.id.btnDiag).setOnClickListener { showDiag() }
        findViewById<MaterialButton>(R.id.btnDiagCopy).setOnClickListener { copyDiag() }
        findViewById<MaterialButton>(R.id.btnDiagExport).setOnClickListener { exportDiag() }
        findViewById<MaterialButton>(R.id.btnDiagClear).setOnClickListener {
            Diag.clear(); Diag.log("service", "诊断日志已清空")
            Toast.makeText(this, R.string.diag_cleared, Toast.LENGTH_SHORT).show()
        }

        Diag.log("app", "界面打开 Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT} " +
            "本地网络=${localNetworkOk()} 无障碍=${a11yEnabled()} 电池无限制=${batteryOk()} " +
            "屏幕采集=${CaptureService.instance != null} 地址=${Prefs.localIps().joinToString(",")}")
        requestRuntimePermissions()
        // Quiet auto-check on open (throttled inside Updater); only a small
        // in-page hint when a new version exists, never a dialog.
        if (prefs.autoUpdate) checkUpdate(manual = false)
    }

    private fun saveMinutes(et: EditText, set: (Int) -> Unit, get: () -> Int) {
        val v = et.text.toString().toIntOrNull()
        if (v == null || v !in 0..10080) {
            et.setText(get().toString())
            Toast.makeText(this, R.string.minutes_range, Toast.LENGTH_SHORT).show()
        } else if (v != get()) {
            set(v)
            RemoteService.instance?.onSettingsChanged()
        }
    }

    // ================= Picture / custom stream settings =================
    // Defaults are all automatic (0): nothing here changes the stream
    // until the user picks a preset or enters a value. Every change is
    // persisted and applied to connected web pages immediately.

    private fun setupStreamUi() {
        findViewById<MaterialButton>(R.id.btnPresetAuto).setOnClickListener { applyPreset(0) }
        findViewById<MaterialButton>(R.id.btnPresetNative).setOnClickListener { applyPreset(-1) }
        findViewById<MaterialButton>(R.id.btnPreset1080).setOnClickListener { applyPreset(1080) }
        findViewById<MaterialButton>(R.id.btnPreset720).setOnClickListener { applyPreset(720) }
        findViewById<MaterialButton>(R.id.btnPreset540).setOnClickListener { applyPreset(540) }
        findViewById<MaterialButton>(R.id.btnPreset360).setOnClickListener { applyPreset(360) }

        val etW = findViewById<EditText>(R.id.streamW)
        val etH = findViewById<EditText>(R.id.streamH)
        val etFps = findViewById<EditText>(R.id.streamFps)
        val etKbps = findViewById<EditText>(R.id.streamKbps)
        fun EditText.onDone(save: (EditText) -> Unit) {
            setOnEditorActionListener { v, id, _ ->
                if (id == EditorInfo.IME_ACTION_DONE) { save(v as EditText); v.clearFocus() }
                false
            }
            setOnFocusChangeListener { v, has -> if (!has) save(v as EditText) }
        }
        etW.onDone { saveStreamSize(it, isWidth = true) }
        etH.onDone { saveStreamSize(it, isWidth = false) }
        etFps.onDone { saveStreamFps(it) }
        etKbps.onDone { saveStreamKbps(it) }

        findViewById<MaterialSwitch>(R.id.swAspectLock).setOnCheckedChangeListener { _, on ->
            if (streamUiUpdating) return@setOnCheckedChangeListener
            prefs.aspectLock = on
            applyStreamUi()
        }
        findViewById<MaterialSwitch>(R.id.swKbpsAuto).setOnCheckedChangeListener { _, on ->
            if (streamUiUpdating) return@setOnCheckedChangeListener
            prefs.streamKbps = if (on) 0 else autoKbpsEstimate()
            applyStreamUi()
        }

        findViewById<MaterialSwitch>(R.id.swGameCompat).apply {
            isChecked = prefs.gameCompat
            setOnCheckedChangeListener { _, on ->
                prefs.gameCompat = on
                if (on) RemoteService.instance?.setCursorEnabled(false)
            }
        }
        findViewById<MaterialSwitch>(R.id.swCursor).setOnCheckedChangeListener { _, on ->
            if (streamUiUpdating) return@setOnCheckedChangeListener
            val svc = RemoteService.instance
            if (svc != null) svc.setCursorEnabled(on) else prefs.showCursor = on
        }
        findViewById<MaterialButton>(R.id.btnCursorSize).setOnClickListener {
            val sizes = listOf(20, 28, 40)
            val i = sizes.indexOf(prefs.cursorSize)
            prefs.cursorSize = sizes[(i + 1) % sizes.size]
            RemoteService.instance?.applyCursorSettings()
            syncStreamUi()
        }
        findViewById<MaterialButton>(R.id.btnCursorColor).setOnClickListener {
            prefs.cursorColor = (prefs.cursorColor + 1) % 5
            RemoteService.instance?.applyCursorSettings()
            syncStreamUi()
        }

        val slider = findViewById<Slider>(R.id.sliderFps)
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !etFps.hasFocus()) etFps.setText(value.toInt().toString())
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(s: Slider) { sliderDragging = true }
            override fun onStopTrackingTouch(s: Slider) {
                sliderDragging = false
                prefs.streamFps = s.value.toInt()
                applyStreamUi()
            }
        })
        syncStreamUi()
    }

    /** Presets are defined by the short edge; 0 = automatic, -1 = native. */
    private fun applyPreset(shortEdge: Int) {
        val sz = DeviceInfo.screenSize(this)
        when {
            shortEdge == 0 -> {
                prefs.streamWidth = 0
                prefs.streamHeight = 0
            }
            shortEdge < 0 -> {
                // Native panel size (may exceed the 2560 protocol clamp;
                // the encoder shrinks it if unsupported).
                prefs.streamWidth = sz.x
                prefs.streamHeight = sz.y
            }
            else -> {
                val s = minOf(shortEdge, minOf(sz.x, sz.y))
                if (sz.x <= sz.y) {
                    prefs.streamWidth = s
                    prefs.streamHeight = ((s.toLong() * sz.y + sz.x - 1) / sz.x).toInt()
                } else {
                    prefs.streamHeight = s
                    prefs.streamWidth = ((s.toLong() * sz.x + sz.y - 1) / sz.y).toInt()
                }
            }
        }
        applyStreamUi()
    }

    private fun saveStreamSize(et: EditText, isWidth: Boolean) {
        val cur = if (isWidth) prefs.streamWidth else prefs.streamHeight
        val v = et.text.toString().toIntOrNull()
        if (v == null || (v != 0 && v != cur && v !in StreamMath.MIN_SIDE..StreamMath.MAX_SIDE)) {
            et.setText(cur.toString())
            Toast.makeText(this, R.string.stream_range_size, Toast.LENGTH_SHORT).show()
            return
        }
        if (isWidth) prefs.streamWidth = v else prefs.streamHeight = v
        // With the aspect lock on, editing one side fills in the other.
        if (prefs.aspectLock && v > 0) {
            val sz = DeviceInfo.screenSize(this)
            if (isWidth) prefs.streamHeight = ((v.toLong() * sz.y + sz.x - 1) / sz.x).toInt()
            else prefs.streamWidth = ((v.toLong() * sz.x + sz.y - 1) / sz.y).toInt()
        }
        applyStreamUi()
    }

    private fun saveStreamFps(et: EditText) {
        val v = et.text.toString().toIntOrNull()
        if (v == null || (v != 0 && v !in StreamMath.MIN_FPS..StreamMath.MAX_FPS)) {
            et.setText(prefs.streamFps.toString())
            Toast.makeText(this, R.string.stream_range_fps, Toast.LENGTH_SHORT).show()
            return
        }
        prefs.streamFps = v
        applyStreamUi()
    }

    private fun saveStreamKbps(et: EditText) {
        if (prefs.streamKbps == 0) return // automatic: field shows the estimate
        val v = et.text.toString().toIntOrNull()
        if (v == null || v !in StreamMath.MIN_KBPS..StreamMath.MAX_KBPS) {
            et.setText(prefs.streamKbps.toString())
            Toast.makeText(this, R.string.stream_range_kbps, Toast.LENGTH_SHORT).show()
            return
        }
        prefs.streamKbps = v
        applyStreamUi()
    }

    /** Automatic-bitrate estimate for the current setting (for display and
     *  as the starting value when the user switches automatic off). */
    private fun autoKbpsEstimate(): Int {
        val sz = DeviceInfo.screenSize(this)
        val boxW = if (prefs.streamWidth > 0 || prefs.streamHeight > 0) prefs.streamWidth else 480
        val boxH = if (prefs.streamWidth > 0 || prefs.streamHeight > 0) prefs.streamHeight else 0
        val fit = StreamMath.fit(boxW, boxH, sz.x, sz.y, prefs.aspectLock)
        val fps = if (prefs.streamFps > 0) prefs.streamFps else 60
        return StreamMath.autoKbps(fit.w, fit.h, fps)
    }

    private fun applyStreamUi() {
        RemoteService.instance?.applyStreamSettings()
        syncStreamUi()
    }

    /** Reflect persisted settings (possibly changed from the web page) and
     *  the actual encoder values, without disturbing an edit in progress. */
    private fun syncStreamUi() {
        streamUiUpdating = true
        try {
            fun syncEt(id: Int, value: String) {
                val et = findViewById<EditText>(id)
                if (!et.hasFocus() && et.text.toString() != value) et.setText(value)
            }
            syncEt(R.id.streamW, prefs.streamWidth.toString())
            syncEt(R.id.streamH, prefs.streamHeight.toString())
            syncEt(R.id.streamFps, prefs.streamFps.toString())
            val kbpsAuto = prefs.streamKbps == 0
            syncEt(R.id.streamKbps,
                if (kbpsAuto) autoKbpsEstimate().toString() else prefs.streamKbps.toString())
            findViewById<EditText>(R.id.streamKbps).isEnabled = !kbpsAuto
            val swAspect = findViewById<MaterialSwitch>(R.id.swAspectLock)
            if (swAspect.isChecked != prefs.aspectLock) swAspect.isChecked = prefs.aspectLock
            val swAuto = findViewById<MaterialSwitch>(R.id.swKbpsAuto)
            if (swAuto.isChecked != kbpsAuto) swAuto.isChecked = kbpsAuto
            if (!sliderDragging) {
                val slider = findViewById<Slider>(R.id.sliderFps)
                val v = (if (prefs.streamFps > 0) prefs.streamFps else 60).toFloat()
                if (slider.value != v) slider.value = v
            }
            val swCursor = findViewById<MaterialSwitch>(R.id.swCursor)
            if (swCursor.isChecked != prefs.showCursor) swCursor.isChecked = prefs.showCursor
            findViewById<MaterialButton>(R.id.btnCursorSize).text = getString(
                when (prefs.cursorSize) {
                    20 -> R.string.cursor_size_small
                    40 -> R.string.cursor_size_large
                    else -> R.string.cursor_size_medium
                }
            )
            findViewById<MaterialButton>(R.id.btnCursorColor).text = getString(
                when (prefs.cursorColor) {
                    1 -> R.string.cursor_color_red
                    2 -> R.string.cursor_color_green
                    3 -> R.string.cursor_color_orange
                    4 -> R.string.cursor_color_white
                    else -> R.string.cursor_color_blue
                }
            )
            findViewById<TextView>(R.id.tvStreamSummary).text = streamSummary()
        } finally {
            streamUiUpdating = false
        }
    }

    private fun streamSummary(): String {
        val auto = getString(R.string.stream_auto_value)
        val setting = if (!prefs.hasStreamCustom) {
            getString(R.string.stream_summary_auto)
        } else {
            val size = if (prefs.streamWidth > 0 || prefs.streamHeight > 0)
                "${if (prefs.streamWidth > 0) prefs.streamWidth else auto}×" +
                    "${if (prefs.streamHeight > 0) prefs.streamHeight else auto}"
            else auto
            val fps = if (prefs.streamFps > 0) "${prefs.streamFps} fps" else auto
            val kbps = if (prefs.streamKbps > 0) "${prefs.streamKbps} kbps"
                else getString(R.string.stream_kbps_auto_value, autoKbpsEstimate())
            getString(R.string.stream_summary_set, size, fps, kbps)
        }
        val cs = CaptureService.instance
        val actual = if (cs != null && cs.actW > 0) {
            getString(
                R.string.stream_summary_actual, cs.actW, cs.actH, cs.measuredFps,
                if (cs.measuredKbps > 0) cs.measuredKbps else cs.actKbpsSet
            )
        } else getString(R.string.stream_summary_no_encoder)
        return "$setting\n$actual"
    }

    private fun audioOk(): Boolean =
        ContextCompat.checkSelfPermission(this, "android.permission.RECORD_AUDIO") ==
            PackageManager.PERMISSION_GRANTED

    // ================= In-app update =================

    private fun sizeText(bytes: Long): String =
        if (bytes >= 1_000_000) "%.1f MB".format(bytes / 1e6) else "${bytes / 1000} KB"

    private fun showUpdateAvailable(info: Updater.Info) {
        tvUpdateState.text = getString(R.string.update_available, info.latestVersion, sizeText(info.apkSize))
        if (!downloading) {
            btnDownloadUpdate.visibility = View.VISIBLE
            btnDownloadUpdate.text = getString(
                if (pendingInstallFile?.isFile == true) R.string.update_install else R.string.update_download
            )
        }
    }

    private fun checkUpdate(manual: Boolean) {
        if (manual) {
            btnCheckUpdate.isEnabled = false
            btnCheckUpdate.text = getString(R.string.update_checking)
        }
        Updater.checkAsync(this, force = manual) { info, error ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnCheckUpdate.isEnabled = true
                btnCheckUpdate.text = getString(R.string.update_check)
                when {
                    info == null -> {
                        if (manual) {
                            tvUpdateState.text = getString(R.string.update_check_failed, error ?: "")
                            Toast.makeText(this, getString(R.string.update_check_failed, error ?: ""),
                                Toast.LENGTH_LONG).show()
                        }
                    }
                    info.hasUpdate -> {
                        showUpdateAvailable(info)
                        if (manual) {
                            val notes = info.body.ifBlank { "—" }
                            androidx.appcompat.app.AlertDialog.Builder(this)
                                .setTitle(getString(R.string.update_available_title, info.latestVersion))
                                .setMessage(notes + "\n\n" +
                                    getString(R.string.update_size, sizeText(info.apkSize)))
                                .setPositiveButton(R.string.update_download) { _, _ -> startDownload(info) }
                                .setNegativeButton(R.string.update_later, null)
                                .show()
                        }
                    }
                    else -> {
                        tvUpdateState.text = getString(R.string.update_latest, Updater.currentVersion(this))
                        if (!downloading) btnDownloadUpdate.visibility = View.GONE
                        if (manual) Toast.makeText(this,
                            getString(R.string.update_latest, Updater.currentVersion(this)),
                            Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun startDownload(info: Updater.Info) {
        if (downloading) return
        downloading = true
        pendingInstallFile = null
        val cancel = AtomicBoolean(false)
        downloadCancel = cancel
        btnDownloadUpdate.visibility = View.GONE
        btnCancelDownload.visibility = View.VISIBLE
        progressUpdate.visibility = View.VISIBLE
        progressUpdate.progress = 0
        tvUpdateProgress.visibility = View.VISIBLE
        tvUpdateProgress.text = getString(R.string.update_progress, sizeText(0), sizeText(info.apkSize), 0)
        Updater.download(this, info, cancel,
            onProgress = { done, total ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    progressUpdate.progress = pct
                    tvUpdateProgress.text = getString(
                        R.string.update_progress, sizeText(done), sizeText(total), pct)
                }
            },
            cb = { file, error ->
                runOnUiThread {
                    downloading = false
                    btnCancelDownload.visibility = View.GONE
                    progressUpdate.visibility = View.GONE
                    tvUpdateProgress.visibility = View.GONE
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (file != null) {
                        pendingInstallFile = file
                        tvUpdateState.text = getString(R.string.update_downloaded)
                        btnDownloadUpdate.visibility = View.VISIBLE
                        btnDownloadUpdate.text = getString(R.string.update_install)
                        tryInstall(file)
                    } else {
                        tvUpdateState.text = error ?: ""
                        Toast.makeText(this, error ?: "", Toast.LENGTH_LONG).show()
                        Updater.last?.let { if (it.hasUpdate) showUpdateAvailable(it) }
                    }
                }
            })
    }

    private fun tryInstall(file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.update_need_install_perm_title)
                .setMessage(R.string.update_need_install_perm)
                .setPositiveButton(R.string.update_go_authorize) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
                    }
                }
                .setNegativeButton(R.string.update_later, null)
                .show()
            // pendingInstallFile stays set: the button now reads "安装更新"
            btnDownloadUpdate.visibility = View.VISIBLE
            btnDownloadUpdate.text = getString(R.string.update_install)
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            Toast.makeText(this, R.string.update_after_hint, Toast.LENGTH_LONG).show()
            Diag.log("app", "已拉起系统安装器进行覆盖升级")
        } catch (e: Exception) {
            Diag.logError("app", "拉起更新安装器失败", e)
            Toast.makeText(this,
                getString(R.string.update_install_failed, e.message ?: e.javaClass.simpleName),
                Toast.LENGTH_LONG).show()
        }
    }

    private fun diagText(): String {
        val head = "vitRemote 诊断日志\n" +
            "设备 ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}\n" +
            "本地网络权限=${localNetworkOk()} 无障碍=${a11yEnabled()} 电池无限制=${batteryOk()} " +
            "屏幕采集=${CaptureService.instance != null} 服务器=${RemoteService.instance?.running == true} " +
            "已连接=${RemoteService.instance?.clientCount ?: 0}\n" +
            "地址=${Prefs.localIps().joinToString(",")} 端口=${prefs.port}\n---\n"
        return head + Diag.dump()
    }

    private fun showDiag() {
        val d = resources.displayMetrics.density
        val tv = TextView(this).apply {
            text = diagText()
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
            setTextIsSelectable(true)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.diag_title)
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(R.string.diag_copy) { _, _ -> copyDiag() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportDiag() {
        try {
            val dir = java.io.File(cacheDir, "diag").apply { mkdirs() }
            val f = java.io.File(dir, "vitRemote-diag.txt")
            var text = diagText()
            text += if (prefs.rootEnabled) {
                val pins = prefs.allPins + prefs.displayPin
                val logcat = RootShell.logcatTail(packageName)
                    .lines().filter { line -> pins.none { it.isNotEmpty() && line.contains(it) } }
                    .joinToString("\n")
                "\n\n===== logcat（root 读取，本包名/崩溃相关）=====\n" + logcat
            } else "\n\n===== logcat =====\n（Root 增强未开启，未读取）"
            f.writeText(text)
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "vitRemote 诊断日志")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.diag_export)))
        } catch (e: Throwable) {
            Diag.logError("error", "导出诊断日志失败", e)
            Toast.makeText(this, R.string.diag_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyDiag() {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("vitRemote log", diagText()))
        Toast.makeText(this, R.string.diag_copied, Toast.LENGTH_SHORT).show()
    }

    private fun localNetworkOk(): Boolean = Build.VERSION.SDK_INT < 37 ||
        ContextCompat.checkSelfPermission(this, PERM_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun requestRuntimePermissions() {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 37 && !localNetworkOk()) wanted += PERM_LOCAL_NETWORK
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, "android.permission.POST_NOTIFICATIONS") !=
                PackageManager.PERMISSION_GRANTED) wanted += "android.permission.POST_NOTIFICATIONS"
        // For audio streaming (playback capture); explained next to its row
        if (!audioOk()) wanted += "android.permission.RECORD_AUDIO"
        // Uploads to the public Download folder on Android 9 and below
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(this, "android.permission.WRITE_EXTERNAL_STORAGE") !=
                PackageManager.PERMISSION_GRANTED) wanted += "android.permission.WRITE_EXTERNAL_STORAGE"
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), REQ_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            Diag.log("perm", "运行时权限结果 本地网络=${localNetworkOk()} " +
                permissions.indices.joinToString(",") { "${permissions[it].substringAfterLast('.')}=${grantResults.getOrNull(it) == PackageManager.PERMISSION_GRANTED}" })
            // Rebind the web server only when the local-network grant changed,
            // so granting e.g. the microphone does not drop connected clients
            if (PERM_LOCAL_NETWORK in permissions && localNetworkOk()) restart() else refresh()
        }
    }

    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }

    private fun savePort(et: EditText) {
        val p = et.text.toString().toIntOrNull()
        if (p == null || p !in 1024..65535) {
            et.setText(prefs.port.toString())
            Toast.makeText(this, R.string.port_range, Toast.LENGTH_SHORT).show()
        } else if (p != prefs.port) { prefs.port = p; restart() }
    }

    private fun restart() {
        RemoteService.instance?.applyConfig()
        refresh()
    }

    private fun urls() = Prefs.localIps().map { "http://$it:${prefs.port}" }

    private fun a11yEnabled(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, RemoteService::class.java)
        return s.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun batteryOk() = Build.VERSION.SDK_INT < 23 ||
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    @SuppressLint("BatteryLife")
    private fun requestBattery() {
        if (Build.VERSION.SDK_INT < 23) return
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun refresh() {
        val svc = RemoteService.instance
        val a11y = a11yEnabled()
        val running = svc?.running == true
        // First-run guidance, in order: local network -> accessibility -> battery -> capture
        val (status, ok) = when {
            !localNetworkOk() -> getString(R.string.status_need_local_network) to false
            !a11y -> getString(R.string.status_inactive) to false
            !batteryOk() -> getString(R.string.status_need_battery) to false
            !prefs.enabled -> getString(R.string.status_server_off) to false
            !running -> (RemoteService.lastError ?: getString(R.string.status_starting)) to false
            svc!!.clientCount > 0 -> getString(R.string.status_connected, svc.clientCount) to true
            CaptureService.instance == null -> getString(R.string.status_need_capture) to false
            else -> getString(R.string.status_ready) to true
        }
        findViewById<TextView>(R.id.status).text = status
        findViewById<View>(R.id.dot).background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(getColor(if (ok) R.color.ok else R.color.bad))
        }

        findViewById<TextView>(R.id.url).text = urls().joinToString("\n").ifEmpty { getString(R.string.no_network) }
        findViewById<TextView>(R.id.pin).apply {
            text = prefs.displayPin
            // 16 grouped characters need a smaller size than the 6-digit PIN
            textSize = if (prefs.strongPin) 20f else 36f
            letterSpacing = if (prefs.strongPin) 0.04f else 0.15f
        }
        findViewById<TextView>(R.id.strongPinState).text =
            getString(if (prefs.strongPin) R.string.strong_pin_on else R.string.strong_pin_off)
        val swStrongPin = findViewById<MaterialSwitch>(R.id.swStrongPin)
        if (swStrongPin.isChecked != prefs.strongPin) swStrongPin.isChecked = prefs.strongPin

        btnA11y.text = getString(if (a11y) R.string.perm_on else R.string.perm_enable)
        btnA11y.isEnabled = !a11y
        val localNet = localNetworkOk()
        btnLocalNet.text = getString(if (localNet) R.string.perm_on else R.string.perm_allow)
        btnLocalNet.isEnabled = !localNet
        val audio = audioOk()
        btnAudio.text = getString(if (audio) R.string.perm_on else R.string.perm_allow)
        btnAudio.isEnabled = !audio
        swCapture.isChecked = CaptureService.instance != null

        // Keep settings in sync (e.g. the server auto-off timer flipped the switch)
        val swServer = findViewById<MaterialSwitch>(R.id.swServer)
        if (swServer.isChecked != prefs.enabled) swServer.isChecked = prefs.enabled
        val swWake = findViewById<MaterialSwitch>(R.id.swWake)
        if (swWake.isChecked != prefs.wakeOnConnect) swWake.isChecked = prefs.wakeOnConnect
        val swKeep = findViewById<MaterialSwitch>(R.id.swKeep)
        if (swKeep.isChecked != prefs.keepScreenOn) swKeep.isChecked = prefs.keepScreenOn
        val idleEt = findViewById<EditText>(R.id.idleMin)
        if (!idleEt.hasFocus() && idleEt.text.toString() != prefs.idleMin.toString())
            idleEt.setText(prefs.idleMin.toString())
        val autoOffEt = findViewById<EditText>(R.id.autoOffMin)
        if (!autoOffEt.hasFocus() && autoOffEt.text.toString() != prefs.autoOffMin.toString())
            autoOffEt.setText(prefs.autoOffMin.toString())
        val bat = batteryOk()
        btnBattery.text = getString(if (bat) R.string.perm_on else R.string.perm_allow)
        btnBattery.isEnabled = !bat

        val adm = dpm.isAdminActive(admin)
        btnAdmin.text = getString(if (adm) R.string.perm_on else R.string.perm_allow)
        btnAdmin.isEnabled = !adm

        syncStreamUi()
        fillInfo()
    }

    private fun fillInfo() {
        val rows = ArrayList<Pair<String, String>>()
        rows += getString(R.string.info_model) to "${Build.MANUFACTURER} ${Build.MODEL}"
        rows += getString(R.string.info_android) to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        if (Build.VERSION.SDK_INT >= 23) rows += getString(R.string.info_security_patch) to Build.VERSION.SECURITY_PATCH
        rows += getString(R.string.info_cpu) to "${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"} · " +
            getString(R.string.info_cores, Runtime.getRuntime().availableProcessors())

        registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { b ->
            val lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val chg = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            rows += getString(R.string.info_battery) to
                "$lvl%${if (chg) " · " + getString(R.string.info_charging) else ""} · ${b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0}°C"
        }
        val mi = ActivityManager.MemoryInfo().also { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        rows += getString(R.string.info_ram) to "${gb(mi.totalMem - mi.availMem)} / ${gb(mi.totalMem)}"
        val st = StatFs(Environment.getDataDirectory().path)
        rows += getString(R.string.info_storage) to "${gb(st.totalBytes - st.availableBytes)} / ${gb(st.totalBytes)}"
        val sz = DeviceInfo.screenSize(this)
        rows += getString(R.string.info_display) to "${sz.x}×${sz.y} · ${resources.displayMetrics.densityDpi} dpi"
        rows += getString(R.string.info_ip) to (Prefs.localIps().joinToString(", ").ifEmpty { "—" })
        rows += getString(R.string.info_uptime) to uptime(SystemClock.elapsedRealtime() / 1000)

        // Reuse rows to avoid re-inflating every tick
        while (info.childCount < rows.size) info.addView(row())
        rows.forEachIndexed { i, (k, v) ->
            val r = info.getChildAt(i) as LinearLayout
            (r.getChildAt(0) as TextView).text = k
            (r.getChildAt(1) as TextView).text = v
        }
    }

    private fun row(): LinearLayout {
        val d = resources.displayMetrics.density
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
            addView(TextView(this@MainActivity).apply {
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(getColor(android.R.color.darker_gray))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@MainActivity).apply {
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 1.6f))
        }
    }

    private fun gb(b: Long) = if (b >= 1_000_000_000) "%.1f GB".format(b / 1e9) else "${b / 1_000_000} MB"

    private fun uptime(s: Long): String {
        val d = s / 86400; val h = s % 86400 / 3600; val m = s % 3600 / 60
        return (if (d > 0) "${d}d " else "") + "${h}h ${m}m"
    }

    companion object {
        private const val PERM_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val REQ_PERMISSIONS = 1001
    }
}
