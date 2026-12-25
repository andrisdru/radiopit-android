package com.radiopit.usb

import android.app.Activity
import android.os.Bundle

/**
 * Invisible landing point for "a USB audio device was plugged in".
 *
 * Android only offers to remember USB permission ("Use by default for this USB device") to an app
 * that has an activity registered for [android.hardware.usb.action.USB_DEVICE_ATTACHED], so this
 * exists to be registered. It shows nothing and finishes at once. It is disabled in the manifest and
 * switched on by [UsbDirectController] only while USB direct output is turned on, so people who
 * never use the feature are never asked about their USB headsets.
 */
class UsbAttachedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UsbDirectController.onDeviceAttached(applicationContext)
        finish()
    }
}
