package com.rakib.tappilot

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Notifications.createChannels(this)
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
