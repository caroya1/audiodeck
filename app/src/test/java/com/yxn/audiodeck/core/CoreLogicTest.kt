package com.yxn.audiodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {
    @Test
    fun volumeCurve_isPerceptualAndClamped() {
        assertEquals(0f, VolumeCurve.gainForPercent(-20), 0.0001f)
        assertEquals(0f, VolumeCurve.gainForPercent(0), 0.0001f)
        assertEquals(0.25f, VolumeCurve.gainForPercent(50), 0.0001f)
        assertEquals(0.81f, VolumeCurve.gainForPercent(90), 0.0001f)
        assertEquals(1f, VolumeCurve.gainForPercent(100), 0.0001f)
        assertEquals(1f, VolumeCurve.gainForPercent(180), 0.0001f)
        assertTrue(VolumeCurve.shouldOverride(0))
        assertTrue(VolumeCurve.shouldOverride(99))
        assertFalse(VolumeCurve.shouldOverride(100))
        assertEquals(1, VolumeCurve.restoreNonZero(0))
        assertEquals(60, VolumeCurve.restoreNonZero(60))
        assertEquals(100, VolumeCurve.restoreNonZero(100))
        assertEquals(100, VolumeCurve.restoreNonZero(120))
    }

    @Test
    fun outputDevices_filtersNonMediaAndMatchesStableIdentity() {
        assertTrue(OutputDevices.isMediaCandidate(OutputDevices.TYPE_BUILTIN_SPEAKER))
        assertTrue(OutputDevices.isMediaCandidate(OutputDevices.TYPE_BLUETOOTH_A2DP))
        assertTrue(OutputDevices.isMediaCandidate(OutputDevices.TYPE_USB_HEADSET))
        assertTrue(OutputDevices.isMediaCandidate(OutputDevices.TYPE_BLE_HEADSET))
        assertFalse(OutputDevices.isMediaCandidate(7))   // BLUETOOTH_SCO is communication only
        assertFalse(OutputDevices.isMediaCandidate(18))  // TELEPHONY
        assertFalse(OutputDevices.isMediaCandidate(25))  // REMOTE_SUBMIX
        assertFalse(OutputDevices.isMediaCandidate(30))  // BLE_BROADCAST
        assertFalse(OutputDevices.isMediaCandidate(24))  // BUILTIN_SPEAKER_SAFE

        val speaker = RouteTarget(2, "", "Speaker")
        assertTrue(OutputDevices.sameDevice(speaker, 2, "", "Speaker"))
        assertFalse(OutputDevices.sameDevice(speaker, 1, "", "Earpiece"))
        assertFalse(OutputDevices.sameDevice(speaker, 2, "", "Other"))

        val bt = RouteTarget(8, "AA:BB:CC:DD:EE:FF", "Old Name")
        assertTrue(OutputDevices.sameDevice(bt, 8, "AA:BB:CC:DD:EE:FF", "Renamed Buds"))
        assertFalse(OutputDevices.sameDevice(bt, 8, "11:22:33:44:55:66", "Other Buds"))
        assertFalse(OutputDevices.sameDevice(bt, 26, "AA:BB:CC:DD:EE:FF", "Old Name"))

        assertEquals("本机扬声器", OutputDevices.labelFor(2, "Any Codename"))
        assertEquals("OPPO Enco Clip2", OutputDevices.labelFor(8, "OPPO Enco Clip2"))
        assertEquals("蓝牙音频", OutputDevices.labelFor(8, ""))
        assertEquals("35|addr|name", OutputDevices.deviceKey(35, "addr", "name"))
    }

    @Test
    fun playbackFilter_onlyUserAudiblePlayers() {
        assertTrue(PlaybackFilter.isEligible(10475, 1, 2))   // media, started
        assertTrue(PlaybackFilter.isEligible(10475, 14, 3))  // game, paused
        assertTrue(PlaybackFilter.isEligible(10475, 12, 2))  // navigation guidance
        assertTrue(PlaybackFilter.isEligible(10475, 0, 2))   // unknown media player
        assertFalse(PlaybackFilter.isEligible(1000, 1, 2))   // system uid
        assertFalse(PlaybackFilter.isEligible(2000, 1, 2))   // shell uid
        assertFalse(PlaybackFilter.isEligible(10475, 1, 1))  // idle
        assertFalse(PlaybackFilter.isEligible(10475, 1, 4))  // stopped
        assertFalse(PlaybackFilter.isEligible(10475, 13, 2)) // sonification
        assertFalse(PlaybackFilter.isEligible(10475, 5, 2))  // notification
        assertFalse(PlaybackFilter.isEligible(10475, 6, 2))  // ringtone
        assertFalse(PlaybackFilter.isEligible(10475, 4, 2))  // alarm
        assertFalse(PlaybackFilter.isEligible(10475, 2, 2))  // voice communication
        assertFalse(PlaybackFilter.isEligible(10475, 3, 2))  // voice signalling
        assertFalse(PlaybackFilter.isEligible(10475, 11, 2)) // accessibility
    }

    @Test
    fun volumeKeyGate_singleConsumesAndDoubleEntersNativeVolume() {
        val gate = VolumeKeyGate(idleHideMs = 8000, nativeCooldownMs = 3000)
        assertFalse(gate.visible)
        assertFalse(gate.nativeMode)
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 24, 0, true, 500))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 3, 0, true, 500))

        // Single short press is consumed; the matching UP is consumed too.
        assertEquals(VolumeKeyResult.PANEL, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 24, 0, true, 1000))
        assertTrue(gate.visible)
        assertFalse(gate.nativeMode)
        assertEquals(VolumeKeyResult.PANEL, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 24, 0, true, 1040))

        // Any later press while the panel is open adjusts volume, even 1 s later.
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 25, 0, true, 2000))
        assertFalse(gate.visible)
        assertTrue(gate.nativeMode)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 25, 0, true, 2040))

        // Subsequent presses during the quiet cooldown also step volume natively.
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 24, 0, true, 3000))
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 24, 0, true, 3040))
        assertTrue(gate.nativeMode)
        assertFalse(gate.visible)

        // After more than 3000 ms of quiet, a single press opens the panel again.
        assertEquals(VolumeKeyResult.PANEL, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 24, 0, true, 6001))
        assertTrue(gate.visible)
        assertFalse(gate.nativeMode)
        assertEquals(VolumeKeyResult.PANEL, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 24, 0, true, 6040))

        // Idle timeout / outside tap / Back hide the panel; next single press reopens it.
        gate.onOverlayHidden()
        assertFalse(gate.visible)
        assertEquals(VolumeKeyResult.PANEL, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 25, 0, true, 7000))
        assertTrue(gate.visible)

        // Locked/call state passes the single key straight through for native adjustment.
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 24, 0, false, 7100))
        assertEquals(VolumeKeyResult.PASS_THROUGH, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 24, 0, false, 7140))
        assertFalse(gate.visible)
        assertFalse(gate.nativeMode)

        // Press-and-hold key repeat steps native volume and closes the panel.
        assertEquals(VolumeKeyResult.PANEL, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 24, 0, true, 8000))
        assertTrue(gate.visible)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.onVolumeKey(VolumeKeyGate.ACTION_DOWN, 24, 1, true, 8600))
        assertFalse(gate.visible)
        assertTrue(gate.nativeMode)
        assertEquals(VolumeKeyResult.NATIVE_ADJUST, gate.onVolumeKey(VolumeKeyGate.ACTION_UP, 24, 0, true, 8640))
        gate.forceHide()
        assertFalse(gate.visible)
        assertFalse(gate.nativeMode)
    }
}
