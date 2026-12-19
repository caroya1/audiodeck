package com.yxn.audiodeck.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.yxn.audiodeck.AudioDeckApp
import com.yxn.audiodeck.MainActivity
import com.yxn.audiodeck.R
import com.yxn.audiodeck.audio.AudioPrivilegeClient
import com.yxn.audiodeck.core.AudioUiState
import com.yxn.audiodeck.core.OutputCategory
import com.yxn.audiodeck.core.OutputDevice
import com.yxn.audiodeck.core.ShizukuStatus

class VolumeKeyOverlayController(
    private val service: AccessibilityService,
    private val idleHideMs: Long = DEFAULT_IDLE_HIDE_MS,
    private val onHidden: () -> Unit = {}
) : AudioPrivilegeClient.Listener {
    private val client = (service.application as AudioDeckApp).client
    private val inflater = LayoutInflater.from(service)
    private val wm = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) hide()
        }
    }
    private var receiverRegistered = false
    private var suppressUntil = 0L
    private var requestSeq = 0
    private var root: OverlayRootView? = null
    private var visible = false
    private var actionMessage: String? = null
    private var actionMessageIsError = false
    private var pendingActionKey: String? = null
    private var pendingLabel: String? = null
    private val scheduledHide = Runnable { hide() }

    private data class ChipSpec(
        val label: String,
        val iconRes: Int,
        val selected: Boolean,
        val action: Boolean = false,
        val key: String = "",
        val pending: Boolean = false,
        val onClick: () -> Unit
    )

    init {
        lastFailure = null
        client.addListener(this)
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) {
                service.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                service.registerReceiver(screenReceiver, filter)
            }
            receiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "screen-off receiver unavailable", t)
        }
    }

    fun isVisible(): Boolean = visible

    /** Shows/refreshes the panel and restarts its inactivity timer. Returns false on failure. */
    fun show(): Boolean {
        if (SystemClock.uptimeMillis() < suppressUntil) return false
        actionMessage = null
        actionMessageIsError = false
        try {
            if (!visible) {
                requestSeq++
                val view = inflater.inflate(
                    R.layout.overlay_volume_panel, null, false
                ) as OverlayRootView
                view.contentDescription = "快捷面板"
                applyOverlaySystemBars(view)
                applyScrollHeightCap(view)
                view.findViewById<View>(R.id.overlayCard).layoutParams = buildCardLayoutParams()
                view.onOutsideTouch = { hide() }
                view.onBackPressedAction = { hide() }
                view.onInsideInteraction = {
                    if (visible) scheduleHide(idleHideMs)
                }
                try {
                    wm.addView(view, buildLayoutParams())
                    root = view
                    visible = true
                    lastFailure = null
                } catch (t: Throwable) {
                    root = null
                    visible = false
                    failOverlay("快捷面板窗口被系统拒绝：${t.javaClass.simpleName}")
                    return false
                }
                try {
                    view.requestFocus()
                } catch (_: Throwable) {
                }
            }
            render(client.state)
            scheduleHide(idleHideMs)
            return true
        } catch (t: Throwable) {
            failOverlay("快捷面板渲染失败：${t.javaClass.simpleName}")
            return false
        }
    }

    private fun failOverlay(message: String) {
        val now = SystemClock.uptimeMillis()
        val shouldToast = now >= suppressUntil
        if (shouldToast) suppressUntil = now + FAILURE_RETRY_MS
        lastFailure = message
        Log.w(TAG, message)
        hideInternal()
        if (!shouldToast) return
        try {
            Toast.makeText(service, "声控台快捷面板不可用，请到 App 诊断页查看", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    fun hide() {
        requestSeq++
        actionMessage = null
        actionMessageIsError = false
        pendingActionKey = null
        pendingLabel = null
        hideInternal()
    }

    private fun hideInternal() {
        main.removeCallbacks(scheduledHide)
        val view = root
        val wasVisible = visible || view != null
        root = null
        visible = false
        if (view != null) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
        if (wasVisible) {
            try {
                onHidden()
            } catch (_: Throwable) {
            }
        }
    }

    fun destroy() {
        hide()
        lastFailure = null
        if (receiverRegistered) {
            try {
                service.unregisterReceiver(screenReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        client.removeListener(this)
    }

    override fun onAudioStateChanged(state: AudioUiState) {
        if (!visible) return
        val allowed = state.audioMode == android.media.AudioManager.MODE_NORMAL &&
            isScreenUsable()
        if (!allowed) {
            hide()
            return
        }
        try {
            render(state)
        } catch (t: Throwable) {
            failOverlay("快捷面板刷新失败：${t.javaClass.simpleName}")
        }
    }

    private fun isScreenUsable(): Boolean {
        val power = service.getSystemService(PowerManager::class.java)
        if (power?.isInteractive != true) return false
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) return false
        val audio = service.getSystemService(android.media.AudioManager::class.java)
        return audio?.mode == android.media.AudioManager.MODE_NORMAL
    }

    private fun dispatchRoute(
        key: String,
        label: String,
        block: ((Boolean, String?) -> Unit) -> Unit
    ) {
        if (pendingActionKey != null) return
        pendingActionKey = key
        pendingLabel = label
        actionMessage = null
        actionMessageIsError = false
        val seq = ++requestSeq
        try {
            render(client.state)
        } catch (_: Throwable) {
        }
        block { ok, error ->
            if (seq != requestSeq || !visible) return@block
            pendingActionKey = null
            pendingLabel = null
            onRouteResult(ok, error)
        }
    }

    private fun buildShownChips(
        state: AudioUiState,
        engineReady: Boolean,
        chips: LinearLayout
    ) {
        val specs = ArrayList<ChipSpec>()
        if (engineReady) {
            specs.add(
                ChipSpec(
                    label = "系统默认",
                    iconRes = R.drawable.ic_auto,
                    selected = false,
                    action = true,
                    key = SystemKey,
                    pending = pendingActionKey == SystemKey
                ) {
                    dispatchRoute(SystemKey, "系统默认") { done -> client.followSystem(done) }
                }
            )
            for (device in state.outputs) {
                // There is no remembered preference: highlight only the route
                // that is actually in use right now.
                val selected = device.isEffective
                val key = "device:${device.key}"
                specs.add(
                    ChipSpec(
                        label = device.label,
                        iconRes = iconFor(device),
                        selected = selected,
                        key = key,
                        pending = pendingActionKey == key
                    ) {
                        dispatchRoute(key, device.label) { done -> client.selectOutput(device, done) }
                    }
                )
            }
        }
        specs.add(
            ChipSpec(
                label = "打开声控台",
                iconRes = R.drawable.ic_tune,
                selected = false,
                action = true
            ) { openApp() }
        )

        // Two columns only when the panel is short and every label fits. With
        // several outputs (system default + speaker + earpiece + two BT
        // headsets + open app) use one full-width row per chip so names such as
        // "OPPO Enco Clip2" or "本机扬声器" are never wrapped/truncated.
        val singleColumn = specs.size > 3 ||
            specs.any { it.label.length > 8 } ||
            wm.currentWindowMetrics.bounds.width() < dp(360)
        if (singleColumn) {
            for ((index, spec) in specs.withIndex()) {
                val tv = makeChip(spec, singleColumn = true)
                tv.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = if (index == 0) dp(12) else dp(8)
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                chips.addView(tv)
            }
        } else {
            var index = 0
            while (index < specs.size) {
                val row = LinearLayout(service).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = if (index == 0) dp(12) else dp(10)
                    }
                }
                row.addView(makeChip(specs[index]))
                if (index + 1 < specs.size) {
                    row.addView(makeChip(specs[index + 1]))
                }
                chips.addView(row)
                index += 2
            }
        }
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "快捷面板"
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun applyScrollHeightCap(view: OverlayRootView) {
        val metrics = wm.currentWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val usable = (bounds.height() - insets.top - insets.bottom).coerceAtLeast(dp(240))
        val scrollCap = (usable - dp(24) - dp(106)).coerceAtLeast(dp(120))
        view.findViewById<MaxHeightScrollView>(R.id.overlayScroll).maxHeightPx = scrollCap
    }

    @Suppress("DEPRECATION")
    private fun applyOverlaySystemBars(view: View) {
        val night = (service.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        view.systemUiVisibility = if (night) {
            0
        } else {
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun buildCardLayoutParams(): FrameLayout.LayoutParams {
        val metrics = wm.currentWindowMetrics
        val bounds = metrics.bounds
        val width = minOf(
            (bounds.width() - dp(32)).coerceAtLeast(1),
            dp(640)
        )
        return FrameLayout.LayoutParams(
            width,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
    }

    private fun render(state: AudioUiState) {
        val view = root ?: return
        val currentView = view.findViewById<TextView>(R.id.tvOverlayCurrent)
        val chips = view.findViewById<LinearLayout>(R.id.overlayChips)
        val message = view.findViewById<TextView>(R.id.tvOverlayMessage)
        val engineReady = state.status == ShizukuStatus.READY && state.routeSupported

        val current = state.effectiveLabels.joinToString(" / ").ifBlank { "由系统自动选择" }
        val pending = pendingLabel
        currentView.text = if (pending != null) {
            "正在切换到 $pending…\n当前输出：$current"
        } else {
            "当前输出：$current"
        }
        chips.removeAllViews()
        buildShownChips(state, engineReady, chips)

        val statusMessage = actionMessage ?: when {
            !engineReady && state.status == ShizukuStatus.READY ->
                "当前系统不支持快捷切换输出 · 点按“打开声控台”查看诊断"
            !engineReady -> "Shizuku 未就绪 · 点按“打开声控台”完成授权"
            state.outputs.isEmpty() -> "暂无可用的媒体输出设备"
            else -> null
        }
        if (statusMessage == null) {
            message.visibility = View.GONE
        } else {
            message.visibility = View.VISIBLE
            message.text = statusMessage
            message.setTextColor(
                if (actionMessageIsError) service.getColor(R.color.overlay_error)
                else service.getColor(R.color.overlay_warning)
            )
        }
    }

    private fun onRouteResult(ok: Boolean, error: String?) {
        if (!visible) return
        if (ok) {
            actionMessage = null
            actionMessageIsError = false
        } else {
            actionMessage = "切换失败：${error ?: "未知错误"}"
            actionMessageIsError = true
        }
        // A route tap is an interaction: keep the card for a fresh idle window.
        scheduleHide(idleHideMs)
        try {
            render(client.state)
        } catch (t: Throwable) {
            failOverlay("快捷面板刷新失败：${t.javaClass.simpleName}")
        }
    }

    private fun openApp() {
        hide()
        try {
            val intent = Intent(service, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            service.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    private fun scheduleHide(delayMs: Long) {
        main.removeCallbacks(scheduledHide)
        main.postDelayed(scheduledHide, delayMs)
    }

    private fun makeChip(spec: ChipSpec, singleColumn: Boolean = false): TextView {
        val tv = TextView(service)
        tv.text = spec.label
        tv.textSize = 19f
        tv.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        tv.includeFontPadding = false
        tv.maxLines = 2
        tv.ellipsize = TextUtils.TruncateAt.END
        tv.setLineSpacing(0f, 1.05f)
        val highlighted = spec.selected || spec.pending
        tv.setTextColor(
            if (highlighted) service.getColor(R.color.overlay_text) else 0xFFF4F7FF.toInt()
        )
        tv.background = service.getDrawable(
            when {
                highlighted -> R.drawable.bg_overlay_chip_selected
                spec.action -> R.drawable.bg_overlay_action
                else -> R.drawable.bg_overlay_chip
            }
        )
        val icon: Drawable? = service.getDrawable(spec.iconRes)?.mutate()
        if (icon != null) {
            val size = dp(30)
            icon.setBounds(0, 0, size, size)
            icon.setTint(if (highlighted) 0xFFFFFFFF.toInt() else 0xFFCFE0FF.toInt())
            tv.setCompoundDrawables(icon, null, null, null)
        }
        tv.compoundDrawablePadding = dp(8)
        tv.setPadding(dp(14), dp(12), dp(12), dp(12))
        tv.minimumHeight = dp(76)
        tv.isAllCaps = false
        tv.isClickable = true
        tv.isFocusable = true
        tv.isSelected = highlighted
        tv.setOnClickListener { spec.onClick() }
        if (!singleColumn) {
            tv.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = dp(5)
                marginEnd = dp(5)
            }
        }
        return tv
    }

    private fun iconFor(device: OutputDevice): Int = when (device.category) {
        OutputCategory.SPEAKER, OutputCategory.OTHER -> R.drawable.ic_speaker
        OutputCategory.EARPIECE -> R.drawable.ic_earpiece
        OutputCategory.BLUETOOTH, OutputCategory.BLE -> R.drawable.ic_bluetooth
        OutputCategory.WIRED -> R.drawable.ic_headphones
        OutputCategory.USB -> R.drawable.ic_usb
    }

    private fun dp(value: Int): Int =
        (value * service.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val TAG = "AudioDeckOverlay"
        private const val SystemKey = "system_default"
        private const val DEFAULT_IDLE_HIDE_MS = 8000L
        private const val FAILURE_RETRY_MS = 3000L

        @Volatile
        var lastFailure: String? = null
            private set
    }
}
