package com.samikrc.smsrelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts the relay service after device reboot (spec §3.6).
 *
 * Without this, the foreground service — and with it the retry watchdog and
 * protection against process death — would silently vanish after every reboot
 * until the user happened to open the app again.
 */
class BootReceiver : BroadcastReceiver() {

    /**
     * Starts the foreground service on boot completed.
     *
     * @param context receiver context
     * @param intent the BOOT_COMPLETED broadcast; other intents are ignored
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        RelayService.start(context.applicationContext)
    }
}
