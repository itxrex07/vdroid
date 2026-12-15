package com.ark.vdroid

import android.app.Application
import android.content.Context
import com.ark.vdroid.container.ContainerConfig
import com.ark.vdroid.container.ContainerLogger
import com.ark.vdroid.container.ContainerSdk

class VdroidApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        ContainerSdk.attachBase(
            app = this,
            config = ContainerConfig(
                logger = ContainerLogger.File(maxRetentionHours = 24),
                installCrashHandler = true
            )
        )
    }

    override fun onCreate() {
        super.onCreate()
        ContainerSdk.onCreate(this)
        if (!ContainerSdk.isHostMainProcess(this)) return
    }
}
