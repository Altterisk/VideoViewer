package dev.videoviewer

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Crashes.install(this)
    }
}
