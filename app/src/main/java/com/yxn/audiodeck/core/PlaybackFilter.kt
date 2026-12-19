package com.yxn.audiodeck.core

object PlaybackFilter {
    // Only media-like playback is intentionally adjustable. Alarm, voice
    // communication, ringtone/notification, accessibility and assistant usages
    // stay exclusively under system control.
    private val allowedUsages = setOf(
        0,  // USAGE_UNKNOWN
        1,  // USAGE_MEDIA
        12, // USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        14  // USAGE_GAME
    )

    fun isEligible(uid: Int, usage: Int, state: Int): Boolean {
        if (uid < 10000) return false
        if (state != 2 && state != 3) return false // STARTED or PAUSED
        return usage in allowedUsages
    }
}
