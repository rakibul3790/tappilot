package com.rakib.tappilot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** After a restart or an app update: reconnect to the relay. Mode is always Off. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try { Schedules.armAll(context) } catch (e: Exception) { }
        if (!SecureStore.hasToken()) return
        try {
            RelayService.start(context)
        } catch (e: Exception) {
            // Some phones refuse a start this early; the user opening the app starts it again.
        }
    }
}
