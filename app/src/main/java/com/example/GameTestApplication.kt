package com.example

import android.app.Application

class GameTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (AgentStateBus.foregroundPackage.value.isEmpty()) {
            AgentStateBus.setForegroundPackage(packageName)
        }
    }
}
