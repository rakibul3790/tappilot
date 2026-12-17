package com.rakib.tappilot

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

class PhoneAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ApprovalOverlay.onServiceUp(this)
        RelayService.stateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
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
        if (instance === this) instance = null
        ApprovalOverlay.onServiceDown()
        RelayService.stateChanged()
    }

    private var lastPackage: String? = null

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
        return rootInActiveWindow?.packageName?.toString()
    }

    companion object {
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set
    }
}
