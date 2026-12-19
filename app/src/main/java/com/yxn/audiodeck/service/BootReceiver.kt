package com.yxn.audiodeck.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yxn.audiodeck.data.AppPrefs

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!AppPrefs(context).keepAlive) return
        try {
            MixerService.start(context)
        } catch (_: Throwable) {
            // HyperOS may still require the user to allow auto-start.
        }
    }
}
