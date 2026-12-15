package com.ark.vdroid.waxmoon.engine

import android.annotation.SuppressLint
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Process

/**
 * Data-driven guest compatibility layer (inspired by LBE WhiteLists & chaos).
 * Applies per-process shims once a guest [Application] binds in a `:proxy.*` process:
 *  - 3-point `IPackageManager` signature/version spoof ([GmsSignatureSpoof])
 *  - `ContextImpl.mOpPackageName` / `mAttributionSource` alignment to guest package
 *  - OkHttp 5 `PlatformInitializer` & AndroidX `AppInitializer` fallback
 */
object CompatQuirks {
    private const val TAG = "CompatQuirks"
    private const val HOST_APP_CLASS = "com.ark.vdroid.waxmoon.WaxmoonApplication"

    fun applyForGuestApplications(hostPackageName: String): Boolean {
        return runCatching {
            val atCls = Class.forName("android.app.ActivityThread")
            val at = atCls.getMethod("currentActivityThread").invoke(null) ?: return false
            val appsField = atCls.getDeclaredField("mAllApplications").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val apps = appsField.get(at) as? List<Application> ?: return false
            var foundGuest = false
            for (app in apps) {
                if (app.javaClass.name == HOST_APP_CLASS) continue
                foundGuest = true
                GmsSignatureSpoof.installIfProxy(app)
                alignContextIdentity(app, hostPackageName)
                initOkHttpAndStartup(app)
            }
            foundGuest
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun alignContextIdentity(app: Application, hostPackageName: String) {
        val guestPkg = app.packageName
        if (guestPkg.isNullOrBlank() || guestPkg == hostPackageName) return
        val base = (app as? ContextWrapper)?.baseContext ?: return
        runCatching {
            val cls = base.javaClass
            runCatching {
                val opField = cls.getDeclaredField("mOpPackageName").apply { isAccessible = true }
                if (opField.get(base) == hostPackageName) {
                    opField.set(base, guestPkg)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    val attrField = cls.getDeclaredField("mAttributionSource").apply { isAccessible = true }
                    val current = attrField.get(base) as? AttributionSource
                    if (current != null && current.packageName == hostPackageName) {
                        val updated = AttributionSource.Builder(Process.myUid())
                            .setPackageName(guestPkg)
                            .setAttributionTag(current.attributionTag)
                            .build()
                        attrField.set(base, updated)
                        PersistentLog.i(TAG, "Aligned AttributionSource for $guestPkg")
                    }
                }
            }
        }
    }

    private fun initOkHttpAndStartup(app: Application) {
        val cl = app.classLoader
        val okHttpInited = runCatching {
            val okHttpCls = Class.forName("okhttp3.OkHttp", false, cl)
            val instance = okHttpCls.getField("INSTANCE").get(null)
            okHttpCls.getMethod("initialize", Context::class.java).invoke(instance, app)
            true
        }.getOrDefault(false)
        val platformInited = runCatching {
            val initCls = Class.forName("okhttp3.internal.platform.PlatformInitializer", true, cl)
            val inst = initCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            initCls.getMethod("create", Context::class.java).invoke(inst, app)
            true
        }.getOrDefault(false)
        if (okHttpInited || platformInited) {
            PersistentLog.i(TAG, "Startup shim for ${app.packageName}: okHttp=$okHttpInited platform=$platformInited")
        }
    }
}
