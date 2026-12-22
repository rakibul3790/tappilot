package com.rakib.tappilot

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Notifications.createChannels(this)
        ModeManager.addListener { ControlTile.ping(this); TapWidget.refresh(this) }
        try { Schedules.armAll(this) } catch (e: Exception) { }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
