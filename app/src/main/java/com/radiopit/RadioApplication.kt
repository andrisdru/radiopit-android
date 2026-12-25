package com.radiopit

import android.app.Application
import com.radiopit.audiofx.EqualizerController
import com.radiopit.data.preferences.UserPreferences
import com.radiopit.usb.UsbDirectController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RadioApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // Restore the saved EQ curve up front: the Equalizer screen can be opened before the
        // player service exists, and the processor must already hold the persisted gains by the
        // time the service builds the audio sink.
        EqualizerController.init(this)

        // USB direct output follows its setting for the whole life of the process, not just while the
        // player service runs: the "remember this USB device" registration and the permission prompt
        // on plug-in have to work before anything is playing.
        val prefs = UserPreferences(this)
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            prefs.usbDirectFlow().collect { UsbDirectController.setEnabled(this@RadioApplication, it) }
        }
    }
}
