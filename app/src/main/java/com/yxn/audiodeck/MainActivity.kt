package com.yxn.audiodeck

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.yxn.audiodeck.audio.AudioPrivilegeClient
import com.yxn.audiodeck.core.AudioUiState
import com.yxn.audiodeck.core.OutputCategory
import com.yxn.audiodeck.core.OutputDevice
import com.yxn.audiodeck.core.ShizukuStatus
import com.yxn.audiodeck.data.AppPrefs
import com.yxn.audiodeck.service.MixerService
import com.yxn.audiodeck.service.VolumeKeyAccessibilityService
import com.yxn.audiodeck.service.VolumeKeyOverlayController
import kotlin.math.roundToInt

class MainActivity : Activity(), AudioPrivilegeClient.Listener {
    private lateinit var client: AudioPrivilegeClient
    private lateinit var prefs: AppPrefs
    private lateinit var inflater: LayoutInflater

    private lateinit var tvStatus: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var btnShizukuAction: Button
    private lateinit var tvCurrentOutput: TextView
    private lateinit var tvOutputNotice: TextView
    private lateinit var llOutputs: LinearLayout
    private lateinit var tvEmptyOutputs: TextView
    private lateinit var tvMasterPercent: TextView
    private lateinit var masterSeek: SeekBar
    private lateinit var llApps: LinearLayout
    private lateinit var tvEmptyApps: TextView
    private lateinit var tvA11yStatus: TextView
    private lateinit var btnOpenAccessibility: Button
    private lateinit var swKeepAlive: Switch
    private lateinit var tvKeepAliveRuntime: TextView
    private lateinit var btnBatterySettings: Button
    private lateinit var tvDiagnostics: TextView

    private var latestState = AudioUiState()
    private var activeSwitchLabel: String? = null
    private var activeSwitchKey: String? = null
    private var routeToast: Toast? = null
    private var shizukuAutoRequested = false
    private var notificationAsked = false
    private var masterTracking = false
    private var suppressMaster = false
    private var appsSignature: String = ""
    private val appRows = LinkedHashMap<String, AppRowHolder>()
    private val packageUidCache = HashMap<String, Int>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pushRunnable = Runnable { pushTargetsNow() }

    private data class AppRowModel(
        val key: String,
        val uid: Int?,
        val packageName: String?,
        val label: String,
        val icon: Drawable?,
        val percent: Int,
        val active: Boolean,
        val playing: Boolean,
        val status: String
    )

    private class AppRowHolder(
        val key: String,
        val view: View,
        val icon: ImageView,
        val name: TextView,
        val status: TextView,
        val percentText: TextView,
        val seek: SeekBar,
        val mute: TextView,
        val reset: TextView,
        var active: Boolean,
        var playing: Boolean,
        var percent: Int,
        var baseStatus: String
    ) {
        var dragging: Boolean = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = (application as AudioDeckApp).client
        prefs = AppPrefs(this)
        inflater = LayoutInflater.from(this)
        shizukuAutoRequested = savedInstanceState?.getBoolean(KEY_AUTO_REQUESTED, false) ?: false
        notificationAsked = savedInstanceState?.getBoolean(KEY_NOTIFICATION_ASKED, false) ?: false
        setContentView(R.layout.activity_main)
        bindViews()
        setupWindow()
        setupListeners()
        if (prefs.keepAlive) MixerService.start(this)
        askNotificationPermissionIfNeeded()
        renderA11yStatus()
        renderBackgroundSwitch()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_AUTO_REQUESTED, shizukuAutoRequested)
        outState.putBoolean(KEY_NOTIFICATION_ASKED, notificationAsked)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        isUiVisible = false
        mainHandler.removeCallbacks(pushRunnable)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Toast.makeText(
                    this,
                    "未授予通知权限：后台服务仍可运行，但通知栏可能不显示常驻通知",
                    Toast.LENGTH_LONG
                ).show()
            }
            updateKeepAliveRuntime()
        }
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        btnShizukuAction = findViewById(R.id.btnShizukuAction)
        tvCurrentOutput = findViewById(R.id.tvCurrentOutput)
        tvOutputNotice = findViewById(R.id.tvOutputNotice)
        llOutputs = findViewById(R.id.llOutputs)
        tvEmptyOutputs = findViewById(R.id.tvEmptyOutputs)
        tvMasterPercent = findViewById(R.id.tvMasterPercent)
        masterSeek = findViewById(R.id.masterSeek)
        llApps = findViewById(R.id.llApps)
        tvEmptyApps = findViewById(R.id.tvEmptyApps)
        tvA11yStatus = findViewById(R.id.tvA11yStatus)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        swKeepAlive = findViewById(R.id.swKeepAlive)
        tvKeepAliveRuntime = findViewById(R.id.tvKeepAliveRuntime)
        btnBatterySettings = findViewById(R.id.btnBatterySettings)
        tvDiagnostics = findViewById(R.id.tvDiagnostics)
    }

    private fun setupWindow() {
        applySystemBarsAppearance()
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        root.requestApplyInsets()
    }

    private fun applySystemBarsAppearance() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (night) 0 else mask, mask)
    }

    private fun setupListeners() {
        btnShizukuAction.setOnClickListener {
            when (latestState.status) {
                ShizukuStatus.NEEDS_PERMISSION, ShizukuStatus.DENIED -> client.requestPermission()
                ShizukuStatus.NOT_RUNNING -> {
                    val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                    if (launch != null) {
                        try {
                            startActivity(launch)
                        } catch (_: Throwable) {
                            client.refresh()
                        }
                    } else {
                        showShizukuHelp()
                    }
                }
                else -> client.refresh()
            }
        }
        btnOpenAccessibility.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "无法打开无障碍设置，请手动进入系统设置", Toast.LENGTH_SHORT).show()
            }
        }
        btnBatterySettings.setOnClickListener {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
                Toast.makeText(this, "无法打开应用信息，请手动进入系统设置", Toast.LENGTH_SHORT).show()
            }
        }
        swKeepAlive.setOnCheckedChangeListener { _, checked ->
            prefs.keepAlive = checked
            if (checked) {
                val requested = MixerService.start(this)
                if (!requested) {
                    prefs.keepAlive = false
                    renderBackgroundSwitch()
                    updateKeepAliveRuntime()
                    Toast.makeText(this, "无法启动前台服务，请检查后台限制后重试", Toast.LENGTH_LONG).show()
                } else {
                    mainHandler.postDelayed({ updateKeepAliveRuntime() }, 1200L)
                }
            } else {
                MixerService.stop(this)
                mainHandler.postDelayed({ updateKeepAliveRuntime() }, 300L)
            }
            updateKeepAliveRuntime()
        }
        findViewById<View>(R.id.btnAddApp).setOnClickListener { showAddAppDialog() }
        masterSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val max = seekBar.max.coerceAtLeast(1)
                val pct = (progress * 100f / max).roundToInt().coerceIn(0, 100)
                tvMasterPercent.text = "$pct%"
                client.setSystemMediaVolume(pct)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                masterTracking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                masterTracking = false
                renderMaster(latestState)
            }
        })
    }

    override fun onStart() {
        super.onStart()
        client.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        isUiVisible = true
        applySystemBarsAppearance()
        client.refresh()
        renderA11yStatus()
        renderBackgroundSwitch()
        renderApps(latestState)
        updateKeepAliveRuntime()
    }

    override fun onPause() {
        isUiVisible = false
        super.onPause()
    }

    override fun onStop() {
        client.removeListener(this)
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemBarsAppearance()
            renderA11yStatus()
            renderBackgroundSwitch()
            updateKeepAliveRuntime()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onAudioStateChanged(state: AudioUiState) {
        latestState = state
        if (state.status == ShizukuStatus.NEEDS_PERMISSION && !shizukuAutoRequested) {
            shizukuAutoRequested = true
            client.requestPermission()
        }
        renderState(state)
    }

    private fun askNotificationPermissionIfNeeded() {
        if (notificationAsked) return
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationAsked = true
            try {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            } catch (_: Throwable) {
            }
        }
    }

    private fun showShizukuHelp() {
        val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        if (launch != null) {
            try {
                startActivity(launch)
                return
            } catch (_: Throwable) {
            }
        }
        AlertDialog.Builder(this)
            .setTitle("需要 Shizuku")
            .setMessage(
                "声控台本身不需要 root，但需要先安装并启动 Shizuku：\n\n" +
                    "1. 安装官方 Shizuku 应用。\n" +
                    "2. 在 Shizuku 中通过无线调试、ADB 或 root 启动服务。\n" +
                    "3. 回到声控台，点“重试连接”并允许 Shizuku 授权。\n\n" +
                    "暂时没有 Shizuku 时，仍可打开主界面和编辑预存音量，但媒体输出与每应用音量不会生效。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun renderState(state: AudioUiState) {
        renderStatus(state)
        renderOutputs(state)
        renderMaster(state)
        renderApps(state)
        renderDiagnostics(state)
        renderA11yStatus()
        updateKeepAliveRuntime()
    }

    private fun renderStatus(state: AudioUiState) {
        when (state.status) {
            ShizukuStatus.READY -> {
                tvStatus.text = "Shizuku 已连接"
                tvStatus.setBackgroundResource(R.drawable.bg_status_ok)
                tvStatus.setTextColor(getColor(R.color.success))
                btnShizukuAction.visibility = View.GONE
            }
            ShizukuStatus.NEEDS_PERMISSION -> {
                tvStatus.text = "需要授权 Shizuku"
                tvStatus.setBackgroundResource(R.drawable.bg_status_warn)
                tvStatus.setTextColor(getColor(R.color.warning))
                btnShizukuAction.visibility = View.VISIBLE
                btnShizukuAction.text = "授权 Shizuku"
            }
            ShizukuStatus.DENIED -> {
                tvStatus.text = "Shizuku 权限被拒绝"
                tvStatus.setBackgroundResource(R.drawable.bg_status_error)
                tvStatus.setTextColor(getColor(R.color.error))
                btnShizukuAction.visibility = View.VISIBLE
                btnShizukuAction.text = "重新申请授权"
            }
            ShizukuStatus.NOT_RUNNING -> {
                val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                tvStatus.text = if (launch != null) "等待 Shizuku 服务" else "未检测到 Shizuku 应用"
                tvStatus.setBackgroundResource(R.drawable.bg_status_warn)
                tvStatus.setTextColor(getColor(R.color.warning))
                btnShizukuAction.visibility = View.VISIBLE
                btnShizukuAction.text = if (launch != null) "打开 Shizuku" else "查看使用帮助"
            }
            ShizukuStatus.API_ERROR -> {
                tvStatus.text = "特权音频接口不可用"
                tvStatus.setBackgroundResource(R.drawable.bg_status_error)
                tvStatus.setTextColor(getColor(R.color.error))
                btnShizukuAction.visibility = View.VISIBLE
                btnShizukuAction.text = "重试连接"
            }
        }
        val builder = StringBuilder(state.statusDetail)
        if (state.lastError != null && state.status == ShizukuStatus.READY) {
            builder.append("\n最近错误：").append(state.lastError)
        }
        tvStatusDetail.text = builder.toString()
    }

    private fun renderOutputs(state: AudioUiState) {
        val current = state.effectiveLabels.joinToString(" / ")
            .ifBlank { "由系统自动选择（未读取到实际路由）" }
        tvCurrentOutput.text = if (activeSwitchLabel != null) {
            "当前实际输出：$current · 正在切换到 $activeSwitchLabel…"
        } else {
            "当前实际输出：$current"
        }

        val notice = when {
            !state.ready -> null
            state.audioMode != android.media.AudioManager.MODE_NORMAL -> "通话或通信中，暂不切换媒体输出。"
            !state.routeSupported -> "当前系统未暴露可用的媒体路由接口，暂不能切换输出。可在下方诊断信息中查看详情。"
            else -> null
        }
        if (notice == null) {
            tvOutputNotice.visibility = View.GONE
        } else {
            tvOutputNotice.visibility = View.VISIBLE
            tvOutputNotice.text = notice
        }

        llOutputs.removeAllViews()
        if (!state.ready) {
            tvEmptyOutputs.visibility = View.VISIBLE
            tvEmptyOutputs.text = when (state.status) {
                ShizukuStatus.NOT_RUNNING -> "Shizuku 服务未运行。启动 Shizuku 并授权后，这里会列出可切换的媒体输出。"
                ShizukuStatus.NEEDS_PERMISSION, ShizukuStatus.DENIED -> "授权 Shizuku 后即可读取并切换媒体输出。"
                else -> "特权音频接口尚未就绪，请查看诊断信息。"
            }
            return
        }

        val enabled = state.routeSupported &&
            state.audioMode == android.media.AudioManager.MODE_NORMAL
        val interactive = enabled && activeSwitchKey == null
        val followView = inflater.inflate(R.layout.item_output, llOutputs, false)
        val followPending = activeSwitchKey == FOLLOW_SWITCH_KEY
        populateOutputRow(
            followView,
            iconRes = R.drawable.ic_auto,
            name = "系统默认",
            detail = if (followPending) "正在清除手动输出偏好，由系统重新决定" else "清除手动指定的输出偏好，由系统决定当前输出",
            selected = followPending,
            badge = if (followPending) "处理中…" else "",
            enabled = interactive
        )
        if (interactive) {
            followView.setOnClickListener {
                if (activeSwitchKey != null) return@setOnClickListener
                activeSwitchKey = FOLLOW_SWITCH_KEY
                activeSwitchLabel = "系统默认"
                renderOutputs(latestState)
                showRouteToast("正在清除手动输出偏好…")
                client.followSystem { ok, error ->
                    activeSwitchKey = null
                    activeSwitchLabel = null
                    renderOutputs(latestState)
                    toastRouteResult(ok, error, if (ok) "已恢复系统默认" else null)
                }
            }
        }
        llOutputs.addView(followView)

        for (device in state.outputs) {
            val view = inflater.inflate(R.layout.item_output, llOutputs, false)
            val effective = device.isEffective
            val pending = activeSwitchKey == device.key
            val selected = effective || pending
            val badge = when {
                pending -> "切换中…"
                effective -> "当前"
                else -> ""
            }
            populateOutputRow(
                view,
                iconRes = iconFor(device),
                name = device.label,
                detail = buildString {
                    append(device.category.displayName)
                    if (device.productName.isNotBlank() && device.productName != device.label) {
                        append(" · ").append(device.productName)
                    }
                    if ((device.category == OutputCategory.BLUETOOTH || device.category == OutputCategory.BLE) &&
                        device.address.isNotBlank()
                    ) {
                        append(" · ").append(device.address.takeLast(5))
                    }
                    if (pending) append(" · 正在切换")
                    else if (effective) append(" · 正在使用")
                },
                selected = selected,
                badge = badge,
                enabled = interactive
            )
            if (interactive) {
                view.setOnClickListener {
                    if (activeSwitchKey != null) return@setOnClickListener
                    activeSwitchKey = device.key
                    activeSwitchLabel = device.label
                    renderOutputs(latestState)
                    showRouteToast("正在切换到 ${device.label}…")
                    client.selectOutput(device) { ok, error ->
                        activeSwitchKey = null
                        activeSwitchLabel = null
                        renderOutputs(latestState)
                        toastRouteResult(ok, error, if (ok) "已切换到 ${device.label}" else null)
                    }
                }
            }
            llOutputs.addView(view)
        }

        if (state.outputs.isEmpty()) {
            tvEmptyOutputs.visibility = View.VISIBLE
            tvEmptyOutputs.text = "当前没有检测到可切换的媒体输出设备。连接蓝牙或 USB 音频后会自动出现。"
        } else {
            tvEmptyOutputs.visibility = View.GONE
        }
    }

    private fun populateOutputRow(
        view: View,
        iconRes: Int,
        name: String,
        detail: String,
        selected: Boolean,
        badge: String,
        enabled: Boolean
    ) {
        view.isSelected = selected
        view.findViewById<ImageView>(R.id.ivOutputIcon).setImageResource(iconRes)
        view.findViewById<TextView>(R.id.tvOutputName).text = name
        view.findViewById<TextView>(R.id.tvOutputDetail).text = detail
        val tvCheck = view.findViewById<TextView>(R.id.tvOutputCheck)
        if (badge.isNotBlank()) {
            tvCheck.visibility = View.VISIBLE
            tvCheck.text = badge
        } else {
            tvCheck.visibility = View.GONE
        }
        view.isEnabled = enabled
        view.alpha = if (enabled || selected) 1f else 0.48f
        view.isClickable = enabled
    }

    private fun toastRouteResult(ok: Boolean, error: String?, successText: String?) {
        val message = if (ok) successText else "切换失败：${error ?: "未知错误"}"
        if (!message.isNullOrBlank()) {
            showRouteToast(message)
        }
    }

    private fun showRouteToast(message: String) {
        routeToast?.cancel()
        routeToast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun iconFor(device: OutputDevice): Int = when (device.category) {
        OutputCategory.SPEAKER, OutputCategory.OTHER -> R.drawable.ic_speaker
        OutputCategory.EARPIECE -> R.drawable.ic_earpiece
        OutputCategory.BLUETOOTH, OutputCategory.BLE -> R.drawable.ic_bluetooth
        OutputCategory.WIRED -> R.drawable.ic_headphones
        OutputCategory.USB -> R.drawable.ic_usb
    }

    private fun renderMaster(state: AudioUiState) {
        val max = state.systemVolumeMax
        if (max <= 0) {
            tvMasterPercent.text = "—"
            return
        }
        masterSeek.max = max
        if (!masterTracking) {
            masterSeek.progress = state.systemVolume.coerceIn(0, max)
            val pct = (state.systemVolume * 100f / max).roundToInt().coerceIn(0, 100)
            tvMasterPercent.text = "$pct%"
        }
    }

    private fun renderA11yStatus() {
        val enabled = VolumeKeyAccessibilityService.isEnabled(this)
        val connected = VolumeKeyAccessibilityService.instance != null
        val overlayFailure = VolumeKeyOverlayController.lastFailure
        when {
            connected && overlayFailure != null -> {
                tvA11yStatus.text = "已开启 · 快捷面板显示失败：$overlayFailure"
                tvA11yStatus.setTextColor(getColor(R.color.error))
                btnOpenAccessibility.text = "管理无障碍服务"
            }
            connected -> {
                tvA11yStatus.text = "已开启 · 系统已连接，按音量键试试"
                tvA11yStatus.setTextColor(getColor(R.color.success))
                btnOpenAccessibility.text = "管理无障碍服务"
            }
            enabled -> {
                tvA11yStatus.text = "已开启 · 等待系统连接服务"
                tvA11yStatus.setTextColor(getColor(R.color.warning))
                btnOpenAccessibility.text = "管理无障碍服务"
            }
            else -> {
                tvA11yStatus.text = "未开启（可选）"
                tvA11yStatus.setTextColor(getColor(R.color.text_secondary))
                btnOpenAccessibility.text = "打开无障碍设置"
            }
        }
    }

    private fun renderBackgroundSwitch() {
        val checked = prefs.keepAlive
        if (swKeepAlive.isChecked != checked) {
            swKeepAlive.setOnCheckedChangeListener(null)
            swKeepAlive.isChecked = checked
            swKeepAlive.setOnCheckedChangeListener { _, value ->
                prefs.keepAlive = value
                if (value) {
                    if (!MixerService.start(this)) {
                        prefs.keepAlive = false
                        Toast.makeText(this, "无法启动前台服务，请检查后台限制后重试", Toast.LENGTH_LONG).show()
                    }
                } else {
                    MixerService.stop(this)
                }
                renderBackgroundSwitch()
                mainHandler.postDelayed({ updateKeepAliveRuntime() }, 1200L)
            }
        }
    }

    private fun updateKeepAliveRuntime() {
        if (!::tvKeepAliveRuntime.isInitialized) return
        val keepAlive = prefs.keepAlive
        val running = MixerService.isRunning
        val notificationAllowed = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        when {
            !keepAlive -> {
                tvKeepAliveRuntime.text = "常驻服务：已关闭"
                tvKeepAliveRuntime.setTextColor(getColor(R.color.text_secondary))
            }
            running && notificationAllowed -> {
                tvKeepAliveRuntime.text = "常驻服务：运行中，常驻通知已启用"
                tvKeepAliveRuntime.setTextColor(getColor(R.color.success))
            }
            running && !notificationAllowed -> {
                tvKeepAliveRuntime.text = "常驻服务：运行中，但未授予通知权限，通知栏可能不显示（仍可在系统设置中开启）"
                tvKeepAliveRuntime.setTextColor(getColor(R.color.warning))
            }
            else -> {
                tvKeepAliveRuntime.text = "常驻服务：尚未运行（可能正在启动，或被系统后台限制拦截）"
                tvKeepAliveRuntime.setTextColor(getColor(R.color.warning))
            }
        }
    }

    // ------------------------- app volume rows -------------------------

    private fun renderApps(state: AudioUiState, force: Boolean = false) {
        val models = buildAppModels(state)
        val signature = models.joinToString("\n") {
            "${it.key}|${it.uid}|${it.active}|${it.playing}|${it.label}"
        }
        val dragging = appRows.values.any { it.dragging }
        if ((force || signature != appsSignature) && !dragging) {
            rebuildAppRows(models)
            appsSignature = signature
        } else if (signature == appsSignature) {
            for (model in models) {
                val holder = appRows[model.key] ?: continue
                if (holder.dragging) continue
                holder.active = model.active
                holder.playing = model.playing
                holder.percent = model.percent
                holder.baseStatus = model.status
                holder.seek.progress = model.percent
                updateAppRowLabels(holder)
            }
        }
        tvEmptyApps.visibility = if (models.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun rebuildAppRows(models: List<AppRowModel>) {
        llApps.removeAllViews()
        appRows.clear()
        for (model in models) {
            val view = inflater.inflate(R.layout.item_app_volume, llApps, false)
            val holder = AppRowHolder(
                key = model.key,
                view = view,
                icon = view.findViewById(R.id.ivAppIcon),
                name = view.findViewById(R.id.tvAppName),
                status = view.findViewById(R.id.tvAppStatus),
                percentText = view.findViewById(R.id.tvAppPercent),
                seek = view.findViewById(R.id.seekApp),
                mute = view.findViewById(R.id.btnAppMute),
                reset = view.findViewById(R.id.btnAppReset),
                active = model.active,
                playing = model.playing,
                percent = model.percent,
                baseStatus = model.status
            )
            holder.icon.setImageDrawable(model.icon ?: getDrawable(R.drawable.ic_app_icon))
            holder.name.text = model.label
            holder.seek.max = 100
            holder.seek.progress = model.percent
            holder.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    holder.percent = progress.coerceIn(0, 100)
                    updateAppRowLabels(holder)
                    persistRowLevel(holder, applyToEngine = true, immediate = false)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    holder.dragging = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    holder.dragging = false
                    holder.percent = seekBar.progress.coerceIn(0, 100)
                    persistRowLevel(holder, applyToEngine = true)
                    if (!holder.active && holder.percent >= 100) {
                        renderApps(latestState, force = true)
                    } else {
                        renderApps(latestState)
                    }
                }
            })
            holder.mute.setOnClickListener { toggleMute(holder) }
            holder.reset.setOnClickListener { resetRow(holder) }
            updateAppRowLabels(holder)
            llApps.addView(view)
            appRows[holder.key] = holder
        }
    }

    private fun updateAppRowLabels(holder: AppRowHolder) {
        holder.percentText.text = "${holder.percent}%"
        holder.mute.text = if (holder.percent == 0) "恢复" else "静音"
        holder.status.text = if (holder.percent == 0) "${holder.baseStatus} · 已静音" else holder.baseStatus
        holder.seek.contentDescription = "${holder.name.text} 音量 ${holder.percent}%"
    }

    private fun persistRowLevel(
        holder: AppRowHolder,
        applyToEngine: Boolean,
        immediate: Boolean = true
    ) {
        clearOtherVolumeKeys(holder.key)
        val percent = holder.percent.coerceIn(0, 100)
        if (percent >= 100) {
            prefs.setVolume(holder.key, 100)
        } else {
            prefs.setVolume(holder.key, percent)
            if (percent > 0) prefs.setLastNonZero(holder.key, percent)
        }
        if (applyToEngine) {
            if (immediate) pushTargets() else scheduleTargetPush()
        }
    }

    private fun toggleMute(holder: AppRowHolder) {
        val newPercent = if (holder.percent > 0) {
            prefs.setLastNonZero(holder.key, holder.percent)
            0
        } else {
            prefs.lastNonZero(holder.key)
        }
        holder.percent = newPercent
        holder.seek.progress = newPercent
        updateAppRowLabels(holder)
        persistRowLevel(holder, applyToEngine = true)
        if (!holder.active && newPercent >= 100) renderApps(latestState, force = true)
    }

    private fun resetRow(holder: AppRowHolder) {
        clearOtherVolumeKeys(holder.key)
        prefs.resetVolume(holder.key)
        holder.percent = 100
        holder.seek.progress = 100
        updateAppRowLabels(holder)
        pushTargets()
        if (!holder.active) renderApps(latestState, force = true)
    }

    /** Removes stale legacy keys for the same UID so a reset cannot resurrect old values. */
    private fun clearOtherVolumeKeys(primaryKey: String) {
        val uid = resolveUid(primaryKey) ?: return
        for (key in prefs.volumes().keys) {
            if (key != primaryKey && resolveUid(key) == uid) {
                prefs.resetVolume(key)
                prefs.resetVolume(primaryKey)
            }
        }
    }

    private fun buildAppModels(state: AudioUiState): List<AppRowModel> {
        val models = LinkedHashMap<String, AppRowModel>()
        val activeByUid = state.players.groupBy { it.uid }
        val pkgsByUid = HashMap<Int, List<String>>()
        for (uid in activeByUid.keys) {
            val pkgs = (try {
                packageManager.getPackagesForUid(uid)?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }).sorted()
            pkgsByUid[uid] = pkgs
            for (pkg in pkgs) packageUidCache[pkg] = uid
        }
        val savedByUid = canonicalSavedByUid(prefs.volumes())
        for ((uid, players) in activeByUid) {
            val pkgs = pkgsByUid[uid].orEmpty()
            val savedEntry = savedByUid[uid]
            val savedKey = savedEntry?.first
            val candidatePkg = pkgs.firstOrNull()
            val key = savedKey ?: when {
                candidatePkg != null && isPackageVisible(candidatePkg) -> candidatePkg
                else -> "uid:$uid"
            }
            val pkg = when {
                savedKey != null && !savedKey.startsWith(UID_PREFIX) -> savedKey
                pkgs.isNotEmpty() -> candidatePkg
                else -> null
            }
            val (label, icon) = appIdentity(pkg, pkgs)
            val percent = savedEntry?.second ?: 100
            val playing = players.any { it.isPlaying }
            val status = if (playing) {
                if (players.size > 1) "正在播放 · ${players.size} 个播放器" else "正在播放"
            } else {
                "已暂停"
            }
            models[key] = AppRowModel(
                key = key,
                uid = uid,
                packageName = pkg,
                label = label,
                icon = icon,
                percent = percent,
                active = true,
                playing = playing,
                status = status
            )
        }
        val activeUids = activeByUid.keys
        for ((uid, savedEntry) in savedByUid) {
            if (uid in activeUids) continue
            val (key, pct) = savedEntry
            if (models.containsKey(key)) continue
            val pkgs = (try {
                packageManager.getPackagesForUid(uid)?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }).sorted()
            val pkg = if (key.startsWith(UID_PREFIX)) pkgs.firstOrNull() else key
            val (label, icon) = appIdentity(pkg, pkgs)
            models[key] = AppRowModel(
                key = key,
                uid = uid,
                packageName = pkg,
                label = label,
                icon = icon,
                percent = pct,
                active = false,
                playing = false,
                status = "已保存 · 下次播放自动应用"
            )
        }
        return models.values.sortedWith(
            compareByDescending<AppRowModel> { it.active }
                .thenByDescending { it.playing }
                .thenBy { it.label.lowercase() }
        )
    }

    private fun appIdentity(pkg: String?, fallbackPkgs: List<String>): Pair<String, Drawable?> {
        val candidates = buildList {
            if (pkg != null) add(pkg)
            addAll(fallbackPkgs)
        }.distinct()
        for (candidate in candidates) {
            try {
                val info: ApplicationInfo = packageManager.getApplicationInfo(candidate, 0)
                val label = info.loadLabel(packageManager).toString().ifBlank { candidate }
                val icon = try {
                    info.loadIcon(packageManager)
                } catch (_: Throwable) {
                    null
                }
                return label to icon
            } catch (_: Throwable) {
            }
        }
        val fallbackLabel = pkg?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: "未知应用"
        return fallbackLabel to null
    }

    private fun resolveUid(key: String): Int? {
        if (key.startsWith(UID_PREFIX)) return key.removePrefix(UID_PREFIX).toIntOrNull()
        packageUidCache[key]?.let { return it }
        return try {
            packageManager.getApplicationInfo(key, 0).uid
        } catch (_: Throwable) {
            null
        }
    }

    private fun isPackageVisible(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * One stable key per UID. If legacy data contains several package keys for a
     * shared UID, a package key (sorted) wins over a uid fallback key.
     */
    private fun canonicalSavedByUid(saved: Map<String, Int>): Map<Int, Pair<String, Int>> {
        val grouped = LinkedHashMap<Int, MutableList<Pair<String, Int>>>()
        for ((key, pct) in saved) {
            val uid = resolveUid(key) ?: continue
            grouped.getOrPut(uid) { ArrayList() }.add(key to pct)
        }
        val result = LinkedHashMap<Int, Pair<String, Int>>()
        for ((uid, entries) in grouped) {
            result[uid] = entries.sortedWith(
                compareBy<Pair<String, Int>> { if (it.first.startsWith(UID_PREFIX)) 1 else 0 }
                    .thenBy { it.first }
            ).first()
        }
        return result
    }

    private fun scheduleTargetPush() {
        mainHandler.removeCallbacks(pushRunnable)
        mainHandler.postDelayed(pushRunnable, 60L)
    }

    private fun pushTargets() {
        mainHandler.removeCallbacks(pushRunnable)
        pushTargetsNow()
    }

    private fun pushTargetsNow() {
        val targets = HashMap<Int, Int>()
        for ((uid, entry) in canonicalSavedByUid(prefs.volumes())) {
            targets[uid] = entry.second
        }
        client.setDesiredVolumes(targets)
    }

    private fun showAddAppDialog() {
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            packageManager.queryIntentActivities(launchIntent, 0)
        } catch (_: Throwable) {
            emptyList()
        }
        data class Entry(val pkg: String, val label: String)
        val occupiedUids = appRows.keys.mapNotNull { resolveUid(it) }.toHashSet()
        val entries = resolved.asSequence()
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName || pkg == SHIZUKU_PACKAGE) return@mapNotNull null
                val label = try {
                    ri.loadLabel(packageManager).toString().ifBlank { pkg }
                } catch (_: Throwable) {
                    pkg
                }
                Entry(pkg, label)
            }
            .distinctBy { it.pkg }
            .filter { !appRows.containsKey(it.pkg) }
            .filter { entry -> resolveUid(entry.pkg)?.let { it !in occupiedUids } ?: true }
            .sortedBy { it.label.lowercase() }
            .toList()
        if (entries.isEmpty()) {
            Toast.makeText(this, "没有可添加的应用（已列出的应用已全部显示）", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("添加应用并预设音量")
            .setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)) { _, which ->
                val entry = entries[which]
                val defaultPercent = 80
                clearOtherVolumeKeys(entry.pkg)
                prefs.setVolume(entry.pkg, defaultPercent)
                prefs.setLastNonZero(entry.pkg, defaultPercent)
                pushTargets()
                renderApps(latestState, force = true)
                Toast.makeText(this, "已为 ${entry.label} 预设 80% 音量，下次播放自动生效", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderDiagnostics(state: AudioUiState) {
        val modeText = when (state.audioMode) {
            android.media.AudioManager.MODE_NORMAL -> "NORMAL"
            android.media.AudioManager.MODE_RINGTONE -> "RINGTONE"
            android.media.AudioManager.MODE_IN_CALL -> "IN_CALL"
            android.media.AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
            else -> state.audioMode.toString()
        }
        val lines = listOf(
            "后端：单进程 ShizukuBinderWrapper（无 UserService）",
            "Shizuku 引擎 UID：${state.engineUid ?: "—"}",
            "媒体策略 ID：${state.mediaStrategyId ?: "—"}",
            "媒体路由接口：${if (state.routeSupported) "可用" else "不可用"}",
            "蓝牙多设备切换：${if (state.bluetoothRouteSupported) "可用" else "不可用"}",
            "播放器音量接口：${if (state.volumeSupported) "可用" else "不可用"}",
            "音频模式：$modeText",
            "活动应用：${state.activeUidCount} 个 · 播放器 ${state.players.size} 个",
            "有效输出：${state.effectiveLabels.joinToString(" / ").ifBlank { "—" }}",
            "最近错误：${state.lastError ?: "无"}",
            "常驻服务：${if (MixerService.isRunning) "运行中" else "未运行"}",
            "无障碍快捷面板：${if (VolumeKeyAccessibilityService.instance != null) "已连接" else if (VolumeKeyAccessibilityService.isEnabled(this)) "等待连接" else "未开启"}",
            "快捷面板状态：${VolumeKeyOverlayController.lastFailure ?: if (VolumeKeyAccessibilityService.instance != null) "正常" else "未运行"}"
        )
        tvDiagnostics.text = lines.joinToString("\n")
    }

    companion object {
        const val ACTION_QUICK_CONTROL = "com.yxn.audiodeck.action.QUICK_CONTROL"
        /** True only while the AudioDeck activity is in the foreground. */
        @Volatile
        var isUiVisible: Boolean = false
            private set
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val UID_PREFIX = "uid:"
        private const val REQ_NOTIFICATIONS = 2001
        private const val KEY_AUTO_REQUESTED = "state_auto_requested"
        private const val KEY_NOTIFICATION_ASKED = "state_notification_asked"
        private const val FOLLOW_SWITCH_KEY = "__system_default__"
    }
}
