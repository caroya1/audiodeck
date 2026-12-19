package com.yxn.audiodeck

import android.app.Application
import com.yxn.audiodeck.audio.AudioPrivilegeClient

class AudioDeckApp : Application() {
    val client: AudioPrivilegeClient by lazy { AudioPrivilegeClient(this) }

    override fun onCreate() {
        super.onCreate()
        client.start()
    }
}
