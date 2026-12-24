package com.meowvd.studio

import android.app.Application

class MeowApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // ShizukuProvider automatically initializes Sui in 12.1.0+ before Application.onCreate()
    }
}
