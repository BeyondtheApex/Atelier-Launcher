package dev.atelier.launcher

import android.app.Application

class LauncherApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(AgentOverlay())
    }
}
