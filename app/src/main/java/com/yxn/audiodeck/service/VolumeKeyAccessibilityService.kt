package com.yxn.audiodeck.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.yxn.audiodeck.AudioDeckApp
import com.yxn.audiodeck.MainActivity
import com.yxn.audiodeck.core.VolumeKeyGate
import com.yxn.audiodeck.core.VolumeKeyResult

/**
 * Volume-key entry point for the quick output panel.
 *
 * A single short volume-key press is consumed and opens the large panel instead
 * of changing volume. Two quick presses (or holding the key) hand volume keys
 * back to the system for native adjustment. While visible, the panel stays until
 * an idle timeout, an outside tap or Back. Only volume/Back keys are inspected;
 * screen content and other keys are never read.
 */
class VolumeKeyAccessibilityService : AccessibilityService() {
    private val gate = VolumeKeyGate(
        idleHideMs = IDLE_HIDE_MS,
        nativeCooldownMs = NATIVE_COOLDOWN_MS
    )
    private var overlay: VolumeKeyOverlayController? = null
    private var backDownConsumed = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            }
        } catch (_: Throwable) {
        }
        overlay?.destroy()
        overlay = VolumeKeyOverlayController(this, IDLE_HIDE_MS) {
            gate.onOverlayHidden()
        }
        instance = this
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            val panel = overlay
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (panel?.isVisible() == true) {
                    backDownConsumed = true
                    panel.hide()
                    return true
                }
                backDownConsumed = false
                return false
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val consume = backDownConsumed
                backDownConsumed = false
                return consume
            }
            return false
        }
        val isVolumeKey = event.keyCode == VolumeKeyGate.KEYCODE_VOLUME_UP ||
            event.keyCode == VolumeKeyGate.KEYCODE_VOLUME_DOWN
        if (!isVolumeKey) return false

        // While the AudioDeck ("声控台") screen itself is in the foreground,
        // every volume key press is ordinary volume adjustment: never open the
        // quick panel over the app and let the system handle the key natively.
        if (MainActivity.isUiVisible) {
            overlay?.let { if (it.isVisible()) it.hide() }
            gate.forceHide()
            return false
        }

        val allowed = canShowOverlay()
        val result = gate.onVolumeKey(
            event.action,
            event.keyCode,
            event.repeatCount,
            allowed,
            SystemClock.uptimeMillis()
        )
        if (!allowed) {
            // Locked, screen off, in a call, etc. Never consume and never show.
            overlay?.hide()
            return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (result) {
                VolumeKeyResult.PANEL -> {
                    val shown = overlay?.show() ?: false
                    if (!shown) {
                        // If the panel cannot be drawn, do not swallow the volume key.
                        gate.forceHide()
                        return false
                    }
                }
                VolumeKeyResult.NATIVE_ADJUST -> {
                    // Double press, native-mode continuation or key repeat.
                    overlay?.hide()
                    adjustNativeMediaVolume(event.keyCode)
                }
                VolumeKeyResult.PASS_THROUGH -> {
                    if (!gate.visible) overlay?.hide()
                }
            }
            (application as AudioDeckApp).client.refreshSystemVolume()
        }
        return result != VolumeKeyResult.PASS_THROUGH
    }

    /**
     * Native media-volume step after a double press / long press. We do this
     * explicitly because a consumed first key plus a focusable panel window can
     * otherwise make the system drop the second key while focus is changing.
     */
    private fun adjustNativeMediaVolume(keyCode: Int) {
        val audio = getSystemService(AudioManager::class.java) ?: return
        val direction = if (keyCode == VolumeKeyGate.KEYCODE_VOLUME_UP) {
            AudioManager.ADJUST_RAISE
        } else {
            AudioManager.ADJUST_LOWER
        }
        try {
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                direction,
                AudioManager.FLAG_SHOW_UI
            )
        } catch (_: Throwable) {
        }
    }

    private fun canShowOverlay(): Boolean {
        if (!isInteractive()) return false
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) return false
        val audio = getSystemService(AudioManager::class.java)
        if (audio?.mode != AudioManager.MODE_NORMAL) return false
        return true
    }

    private fun isInteractive(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isInteractive
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally ignored: the service does not inspect screen content.
    }

    override fun onInterrupt() {
        backDownConsumed = false
        overlay?.hide()
        gate.forceHide()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        backDownConsumed = false
        overlay?.hide()
        gate.forceHide()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun cleanup() {
        backDownConsumed = false
        overlay?.destroy()
        overlay = null
        gate.forceHide()
        if (instance === this) instance = null
    }

    companion object {
        private const val IDLE_HIDE_MS = 8000L
        // After a double-press/hold hands the keys to native volume, keep
        // successive taps in native mode for a generous quiet interval so
        // several steps in a row do not unexpectedly reopen the panel.
        private const val NATIVE_COOLDOWN_MS = 3000L

        @Volatile
        var instance: VolumeKeyAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, VolumeKeyAccessibilityService::class.java)
            val enabled = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (_: Throwable) {
                null
            } ?: return false
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
        }
    }
}
