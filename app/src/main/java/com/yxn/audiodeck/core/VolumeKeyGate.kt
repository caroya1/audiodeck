package com.yxn.audiodeck.core

/**
 * Pure state machine for the volume-key quick panel.
 *
 * - A single short press is consumed and opens the panel (no volume change).
 * - While the panel is open, ANY subsequent volume-key press (no matter how
 *   long after the opening press) counts as volume adjustment: it hides the
 *   panel, enters native volume-adjust mode and reports NATIVE_ADJUST so the
 *   service performs one native media-volume step (with the system UI).
 * - Native mode keeps reporting NATIVE_ADJUST for volume keys until the keys
 *   have been quiet for [nativeCooldownMs]; after that a single press opens the
 *   panel again. The cooldown is deliberately generous for successive taps.
 * - Holding a key (repeat) hands control to native volume immediately.
 *
 * [VolumeKeyResult.PANEL] means consume the event and show/keep the panel.
 * [VolumeKeyResult.NATIVE_ADJUST] means consume it and perform one native media
 * volume step (with the system volume UI) ourselves; this avoids focus-related
 * drops while the panel window is being removed. [PASS_THROUGH] leaves the key
 * untouched for the system (for example on the lock screen or in a call).
 */
class VolumeKeyGate(
    val idleHideMs: Long = 8000L,
    val nativeCooldownMs: Long = 3000L
) {
    var visible: Boolean = false
        private set

    var nativeMode: Boolean = false
        private set

    private var lastNativePressAt: Long = Long.MIN_VALUE
    private var handledDownKey: Int? = null
    private var handledDownWasNative: Boolean = false

    fun onVolumeKey(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        allowed: Boolean,
        now: Long
    ): VolumeKeyResult {
        if (keyCode != KEYCODE_VOLUME_UP && keyCode != KEYCODE_VOLUME_DOWN) {
            return VolumeKeyResult.PASS_THROUGH
        }

        // Locked, screen off, in a call or otherwise not allowed: every event
        // (DOWN or UP, including a stale UP after state changed mid-press) is
        // passed through untouched and any panel/native state is cleared.
        if (!allowed) {
            visible = false
            nativeMode = false
            handledDownKey = null
            handledDownWasNative = false
            lastNativePressAt = Long.MIN_VALUE
            return VolumeKeyResult.PASS_THROUGH
        }

        if (action == ACTION_UP) {
            if (handledDownKey == keyCode) {
                val result = if (handledDownWasNative) {
                    VolumeKeyResult.NATIVE_ADJUST
                } else {
                    VolumeKeyResult.PANEL
                }
                handledDownKey = null
                handledDownWasNative = false
                return result
            }
            return VolumeKeyResult.PASS_THROUGH
        }
        if (action != ACTION_DOWN) return VolumeKeyResult.PASS_THROUGH

        if (nativeMode) {
            val quiet = now - lastNativePressAt
            if (lastNativePressAt != Long.MIN_VALUE && quiet in 0..nativeCooldownMs) {
                visible = false
                lastNativePressAt = now
                handledDownKey = keyCode
                handledDownWasNative = true
                return VolumeKeyResult.NATIVE_ADJUST
            }
            nativeMode = false
            lastNativePressAt = Long.MIN_VALUE
        }

        // Holding a key: leave the panel and let the repeat adjust volume natively.
        if (repeatCount > 0) {
            if (visible) {
                visible = false
                nativeMode = true
                lastNativePressAt = now
                handledDownKey = keyCode
                handledDownWasNative = true
                return VolumeKeyResult.NATIVE_ADJUST
            }
            return VolumeKeyResult.PASS_THROUGH
        }

        if (visible) {
            // Panel is open: any further volume-key press is a request to
            // adjust volume. Close the panel and let this press step natively.
            // There is no short double-press window to miss: the whole time the
            // panel is visible counts as the adjustment window.
            visible = false
            nativeMode = true
            lastNativePressAt = now
            handledDownKey = keyCode
            handledDownWasNative = true
            return VolumeKeyResult.NATIVE_ADJUST
        }

        // Single press, or a later press while already visible: consume and keep/show.
        visible = true
        handledDownKey = keyCode
        handledDownWasNative = false
        return VolumeKeyResult.PANEL
    }

    /** Called when the overlay was hidden by idle timeout, outside tap or Back. */
    fun onOverlayHidden() {
        if (nativeMode) return
        visible = false
        handledDownKey = null
        handledDownWasNative = false
    }

    fun forceHide() {
        visible = false
        nativeMode = false
        handledDownKey = null
        handledDownWasNative = false
        lastNativePressAt = Long.MIN_VALUE
    }

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
    }
}

enum class VolumeKeyResult {
    PASS_THROUGH,
    PANEL,
    NATIVE_ADJUST
}
