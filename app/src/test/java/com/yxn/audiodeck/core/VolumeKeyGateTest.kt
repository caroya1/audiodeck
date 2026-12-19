package com.yxn.audiodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [VolumeKeyGate].
 *
 * Product rule (updated): the first short press opens the panel without
 * changing volume. While that panel is open, ANY later volume-key press is a
 * volume adjustment, no matter how long after the opening press. After that,
 * successive taps stay in native adjustment mode while the quiet gap is within
 * the generous cooldown; only a longer pause makes the next single press open
 * the panel again.
 */
class VolumeKeyGateTest {
    private val up = VolumeKeyGate.KEYCODE_VOLUME_UP
    private val down = VolumeKeyGate.KEYCODE_VOLUME_DOWN
    private val back = 4

    private fun newGate(nativeCooldownMs: Long = 3000L, idleHideMs: Long = 8000L) =
        VolumeKeyGate(idleHideMs = idleHideMs, nativeCooldownMs = nativeCooldownMs)

    private fun VolumeKeyGate.down(
        key: Int = up,
        at: Long,
        repeat: Int = 0,
        allowed: Boolean = true
    ) = onVolumeKey(VolumeKeyGate.ACTION_DOWN, key, repeat, allowed, at)

    private fun VolumeKeyGate.up(
        key: Int = up,
        at: Long,
        allowed: Boolean = true
    ) = onVolumeKey(VolumeKeyGate.ACTION_UP, key, 0, allowed, at)

    private fun assertPanel(gate: VolumeKeyGate) {
        assertTrue("panel visible", gate.visible)
        assertFalse("not native", gate.nativeMode)
    }

    private fun assertNative(gate: VolumeKeyGate) {
        assertFalse("panel hidden", gate.visible)
        assertTrue("native mode", gate.nativeMode)
    }

    private fun assertIdle(gate: VolumeKeyGate) {
        assertFalse("panel hidden", gate.visible)
        assertFalse("native off", gate.nativeMode)
    }

    @Test
    fun defaultsUseGenerousNativeCooldownAndEightSecondIdle() {
        val gate = VolumeKeyGate()
        assertEquals(8000L, gate.idleHideMs)
        assertEquals(3000L, gate.nativeCooldownMs)
        assertIdle(gate)
    }

    @Test
    fun singleUpClickIsConsumedAndShowsPanel() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertPanel(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertPanel(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_080))
        assertPanel(gate)
    }

    @Test
    fun singleDownClickIsConsumedAndShowsPanel() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(down, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(down, 1_040))
        assertPanel(gate)
    }

    @Test
    fun strayReleaseWithoutHandledPressPassesThrough() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 500))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(down, 510))
        assertIdle(gate)

        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(down, 1_040))
        assertPanel(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_080))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_100))
        assertPanel(gate)
    }

    @Test
    fun anySecondPressWhilePanelOpenAdjustsVolumeEvenAfterSeveralSeconds() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertPanel(gate)

        // 5 seconds later the panel is still visible: this must adjust volume,
        // not be ignored as "too late for a double press".
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 6_000))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 6_040))
        assertNative(gate)
    }

    @Test
    fun secondPressNearPanelIdleTimeoutStillAdjustsVolume() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(down, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(down, 1_050))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(down, 8_900))
        assertNative(gate)
    }

    @Test
    fun zeroGapSecondPressAndNativeFollowUpsAreNativeAdjust() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(down, 1_000))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(down, 1_000))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_000))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_000))
    }

    @Test
    fun alternatingKeySecondPressIgnoresStaleReleaseOfFirstKey() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(down, 1_200))
        assertNative(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_230))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(down, 1_240))
        assertNative(gate)
    }

    @Test
    fun repeatWhilePanelVisibleHidesPanelAndEntersNativeMode() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_500, repeat = 1))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_540))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_700, repeat = 5))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_740))
    }

    @Test
    fun repeatWithoutVisiblePanelPassesThroughWithoutEnteringNativeMode() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(up, 1_000, repeat = 1))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(down, 1_100, repeat = 4))
        assertIdle(gate)
    }

    @Test
    fun nativeStepsContinueAcrossMultiplePressesForThreeSeconds() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_340))
        assertNative(gate)

        // 1.2 s gap between steps is well within the relaxed cooldown.
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 2_540))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 2_580))
        // Exactly 3000 ms after the last native press: inclusive boundary stays native.
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(down, 5_540))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(down, 5_580))
        assertNative(gate)

        // 3001 ms of quiet ends native mode; the next single press shows the panel.
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 8_541))
        assertPanel(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 8_580))
        assertPanel(gate)
    }

    @Test
    fun nativeModeExitsAndShowsPanelAfterGapGreaterThanThreeSeconds() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_340))
        // Last native press was at 1300 ms; 3001 ms later native mode has ended.
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 4_301))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 4_340))
        assertPanel(gate)
    }

    @Test
    fun repeatAfterNativeCooldownExpiredPassesThroughAndClearsNativeMode() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_340))
        assertNative(gate)

        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(down, 4_341, repeat = 2))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(down, 4_380))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.down(down, 4_400))
        assertPanel(gate)
    }

    @Test
    fun strayReleaseDuringNativePassesThroughAndDoesNotEndNative() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_340))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_400))
        assertNative(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_410))
        assertNative(gate)
    }

    @Test
    fun customNativeCooldownIsRespectedAtBoundaries() {
        val inclusive = newGate(nativeCooldownMs = 500)
        assertEquals(VolumeKeyResult.PANEL, inclusive.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, inclusive.up(up, 1_020))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, inclusive.down(up, 1_100))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, inclusive.down(down, 1_600))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, inclusive.up(down, 1_620))
        assertNative(inclusive)

        val exclusive = newGate(nativeCooldownMs = 500)
        assertEquals(VolumeKeyResult.PANEL, exclusive.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, exclusive.up(up, 1_020))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, exclusive.down(up, 1_100))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, exclusive.up(up, 1_120))
        assertEquals(VolumeKeyResult.PANEL, exclusive.down(down, 1_601))
        assertPanel(exclusive)
        assertEquals(VolumeKeyResult.PANEL, exclusive.up(down, 1_620))
    }

    @Test
    fun onOverlayHiddenClearsPanelAndPendingPress() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        gate.onOverlayHidden()
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_100))
        assertPanel(gate)
        gate.onOverlayHidden()
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_140))
        assertIdle(gate)
    }

    @Test
    fun onOverlayHiddenDuringNativePreservesNativeAndCooldown() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        gate.onOverlayHidden()
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_340))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(down, 1_500))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(down, 1_540))
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 4_600))
        assertPanel(gate)
    }

    @Test
    fun forceHideClearsPanelAndNativeState() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        gate.forceHide()
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_100))

        val native = newGate()
        assertEquals(VolumeKeyResult.PANEL, native.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, native.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, native.down(up, 1_300))
        native.forceHide()
        assertIdle(native)
        assertEquals(VolumeKeyResult.PASS_THROUGH, native.up(up, 1_340))
        assertEquals(VolumeKeyResult.PANEL, native.down(up, 1_400))
    }

    @Test
    fun allowedFalseFromIdlePassesThroughUntouched() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(up, 1_000, allowed = false))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_040, allowed = false))
        assertIdle(gate)
    }

    @Test
    fun allowedFalseWhilePanelOpenPassesThroughAndClearsPanel() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertPanel(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(down, 1_100, allowed = false))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(down, 1_140, allowed = false))
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_200))
        assertPanel(gate)
    }

    @Test
    fun allowedFalseWhileNativeClearsNativeAndCooldown() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(up, 1_340))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(down, 1_500, allowed = false))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(down, 1_540, allowed = false))
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_600))
        assertPanel(gate)
    }

    @Test
    fun allowedFalseCancelsPendingPanelDownSoReleasePassesAndNextOpens() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.down(up, 1_050, allowed = false))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_080, allowed = false))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_090))
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_100))
        assertPanel(gate)
    }

    @Test
    fun allowedFalseCancelsPendingNativeDownAndNativeCooldown() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(up, 1_300))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.up(up, 1_340, allowed = false))
        assertIdle(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.down(down, 1_350))
        assertPanel(gate)
    }

    @Test
    fun nonVolumeKeysAlwaysPassThroughWithoutChangingState() {
        val gate = newGate()
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, back, 0, true, 500))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, back, 0, true, 510))
        assertIdle(gate)

        assertEquals(VolumeKeyResult.PANEL, gate.down(up, 1_000))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, back, 0, true, 1_010))
        assertPanel(gate)
        assertEquals(VolumeKeyResult.PANEL, gate.up(up, 1_040))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.down(down, 1_350))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, back, 0, false, 1_400))
        assertNative(gate)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.up(down, 1_410))
    }
}
