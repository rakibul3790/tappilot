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
        // Count screen changes from other apps: used to see whether a tap did anything and to reuse a fresh screen read.
        val src = event?.packageName?.toString()
        if (src != null && src != packageName) {
            eventSeq++
            lastEventPkg = src
            pkgSeq[src] = (pkgSeq[src] ?: 0L) + 1
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) stateSeq++
        }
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

    private var light = false

    /**
     * Battery saver: with nobody using the AI, listen only to app switches (no content changes).
     * Back to full when a task starts. Main thread.
     */
    fun setLight(on: Boolean) {
        if (on == light) return
        try {
            val info = serviceInfo ?: return
            info.eventTypes = if (on) android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            else android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            serviceInfo = info
            light = on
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
        /** Goes up on every screen change from another app. */
        @Volatile var eventSeq = 0L
            private set
        @Volatile var lastEventPkg: String? = null
            private set

        /** Changes per app, and app/window switches. Used to tell whether a tap did something. */
        val pkgSeq = java.util.concurrent.ConcurrentHashMap<String, Long>()
        @Volatile var stateSeq = 0L
            private set

        class Mark(val pkg: String?, val pkgN: Long, val state: Long)
        fun mark(pkg: String?) = Mark(pkg, pkg?.let { pkgSeq[it] } ?: 0L, stateSeq)
        fun changedSince(m: Mark) = stateSeq != m.state || (m.pkg != null && (pkgSeq[m.pkg] ?: 0L) != m.pkgN)

        /** Wait up to [ms] for this app's screen to change (or a window switch). */
        fun waitChange(m: Mark, ms: Long): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                if (changedSince(m)) return true
                Thread.sleep(30)
            }
            return changedSince(m)
        }

        /** Wait up to [ms] for the screen to change after [since]. True if it changed. */
        fun waitChange(since: Long, ms: Long): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                if (eventSeq != since) return true
                Thread.sleep(40)
            }
            return eventSeq != since
        }
    }
}
