package com.rakib.tappilot

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

class PhoneAccessibilityService : AccessibilityService() {

    /** Screen on / off / unlocked: refresh what the service sees so the next command reads fresh windows. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    refreshInfo()
                    ScreenReader.forget()
                }
                Intent.ACTION_SCREEN_OFF -> ScreenReader.forget()
            }
            RelayService.stateChanged()
        }
    }
    private var receiverOn = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connectedAt = SystemClock.elapsedRealtime()
        try {
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            })
            receiverOn = true
        } catch (e: Exception) { }
        ScreenReader.forget()
        ApprovalOverlay.onServiceUp(this)
        RelayService.stateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = SystemClock.elapsedRealtime()
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            if (pkg != lastPackage) {
                lastPackage = pkg
                RelayService.stateChanged()
            }
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        down()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        down()
        super.onDestroy()
    }

    private fun down() {
        if (receiverOn) {
            try { unregisterReceiver(screenReceiver) } catch (e: Exception) { }
            receiverOn = false
        }
        // Only the live service may take the overlays down; an old copy dying late must not.
        if (instance === this) {
            instance = null
            ApprovalOverlay.onServiceDown()
            RelayService.stateChanged()
        }
    }

    private var lastPackage: String? = null

    /**
     * Set the same service settings again. Samsung sometimes stops sending the window list after
     * lock/unlock; setting the info again makes Android refresh it. Main thread.
     */
    fun refreshInfo() {
        try {
            val info = serviceInfo ?: return
            serviceInfo = info
        } catch (e: Exception) { }
    }

    /** Package of the app the user is looking at (not system UI, keyboard or our popups). */
    fun currentPackage(): String? {
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive) {
                    w.root?.packageName?.toString()?.let { return it }
                }
            }
        } catch (e: Exception) {
            // windows can fail while the screen changes
        }
        return try { rootInActiveWindow?.packageName?.toString() } catch (e: Exception) { null }
    }

    companion object {
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set
        @Volatile var connectedAt = 0L
            private set
        @Volatile var lastEventAt = 0L
            private set
    }
}
