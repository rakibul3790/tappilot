package com.rakib.tappilot

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.rakib.tappilot.ui.MainActivity

/** Quick Settings tile. Tap: Control on / Off. Long press opens the app (system feature). */
class ControlTile : TileService() {
    private val listener: () -> Unit = { refresh() }

    override fun onStartListening() {
        super.onStartListening()
        ModeManager.addListener(listener)
        refresh()
    }

    override fun onStopListening() {
        ModeManager.removeListener(listener)
        super.onStopListening()
    }

    private fun refresh() {
        val t = qsTile ?: return
        val m = ModeManager.mode
        t.state = if (m == Mode.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        t.label = Config.APP_NAME
        t.subtitle = when (m) { Mode.OFF -> "Off"; Mode.VIEW -> "View only"; Mode.CONTROL -> "Control" }
        t.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (!SecureStore.hasToken() || PhoneAccessibilityService.instance == null) {
            openApp()
            return
        }
        if (ModeManager.mode == Mode.OFF) {
            RelayService.start(this)
            ModeManager.set(Mode.CONTROL, "quick tile")
        } else {
            ModeManager.set(Mode.OFF, "quick tile")
        }
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    companion object {
        /** Ask the system to redraw the tile after the mode changed elsewhere. */
        fun ping(ctx: Context) {
            try { requestListeningState(ctx, ComponentName(ctx, ControlTile::class.java)) } catch (e: Exception) { }
        }
    }
}
