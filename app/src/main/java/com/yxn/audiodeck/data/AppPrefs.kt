package com.yxn.audiodeck.data

import android.content.Context

class AppPrefs(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("audiodeck_v1", Context.MODE_PRIVATE)

    init {
        // The remembered-output feature was removed. Purge any pin keys left
        // by older builds and leave a one-time marker so the privileged client
        // can also clear the matching system-side AudioPolicy preference.
        if (sp.contains(KEY_PIN_TYPE) || sp.contains(KEY_PIN_ADDRESS) || sp.contains(KEY_PIN_NAME)) {
            sp.edit()
                .remove(KEY_PIN_TYPE).remove(KEY_PIN_ADDRESS).remove(KEY_PIN_NAME)
                .putBoolean(KEY_LEGACY_PIN_CLEANUP, true)
                .apply()
        }
    }

    var legacyPinCleanupPending: Boolean
        get() = sp.getBoolean(KEY_LEGACY_PIN_CLEANUP, false)
        set(value) {
            if (value) sp.edit().putBoolean(KEY_LEGACY_PIN_CLEANUP, true).apply()
            else sp.edit().remove(KEY_LEGACY_PIN_CLEANUP).apply()
        }

    fun volumes(): Map<String, Int> {
        val result = LinkedHashMap<String, Int>()
        for ((k, v) in sp.all) {
            if (k.startsWith(VOL_PREFIX) && v is Int) {
                result[k.substring(VOL_PREFIX.length)] = v.coerceIn(0, 99)
            }
        }
        return result
    }

    fun volumeOf(key: String): Int? = sp.getInt(VOL_PREFIX + key, -1).takeIf { it >= 0 }

    fun setVolume(key: String, percent: Int) {
        val p = percent.coerceIn(0, 100)
        val editor = sp.edit()
        if (p >= 100) {
            editor.remove(VOL_PREFIX + key)
        } else {
            editor.putInt(VOL_PREFIX + key, p)
        }
        editor.apply()
    }

    fun lastNonZero(key: String): Int = sp.getInt(LAST_PREFIX + key, 60).coerceIn(1, 100)

    fun setLastNonZero(key: String, percent: Int) {
        sp.edit().putInt(LAST_PREFIX + key, percent.coerceIn(1, 100)).apply()
    }

    fun resetVolume(key: String) {
        sp.edit().remove(VOL_PREFIX + key).remove(LAST_PREFIX + key).apply()
    }

    var keepAlive: Boolean
        get() = sp.getBoolean(KEY_KEEP_ALIVE, true)
        set(value) {
            sp.edit().putBoolean(KEY_KEEP_ALIVE, value).apply()
        }

    companion object {
        private const val VOL_PREFIX = "vol:"
        private const val LAST_PREFIX = "last:"
        private const val KEY_PIN_TYPE = "pin_type_v1"
        private const val KEY_PIN_ADDRESS = "pin_address_v1"
        private const val KEY_PIN_NAME = "pin_name_v1"
        private const val KEY_KEEP_ALIVE = "keep_alive_enabled_v1"
        private const val KEY_LEGACY_PIN_CLEANUP = "legacy_pin_cleanup_pending_v1"
    }
}
