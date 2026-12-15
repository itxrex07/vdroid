package com.ark.vdroid.waxmoon

import android.app.Application
import android.content.Context
import com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine
import com.ark.vdroid.waxmoon.engine.PersistentLog

class WaxmoonApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        PersistentLog.init(this)
        DexWaxmoonEngine.attachBase(this)
    }

    override fun onCreate() {
        super.onCreate()
        DexWaxmoonEngine.onAppCreate()
    }
}
