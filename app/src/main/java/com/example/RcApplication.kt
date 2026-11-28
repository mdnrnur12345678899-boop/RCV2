package com.example

import android.app.Application
import android.content.Context
import com.example.core.AppConfigSync

class RcApplication : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        AppConfigSync.stageAttach(base)
    }

    override fun onCreate() {
        super.onCreate()
        AppConfigSync.stageAppCreate(this)
    }
}
