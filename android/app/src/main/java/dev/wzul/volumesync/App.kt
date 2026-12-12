package dev.wzul.volumesync

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SyncEngine.init(this)
    }
}
