package com.ark.vdroid.waxmoon.engine

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle

enum class EngineProviderRole {
    ADMIN,
    ASSIST,
    TOOL,
    PROXY
}

data class CloneResult(
    val success: Boolean,
    val code: Int,
    val message: String
)

/**
 * Typed seam in front of the obfuscated virtual-space runtime (`o.e.d`).
 * All opcode numbers, proxy-slot reservation, binder IPC, and reflection details sit behind this interface.
 */
interface VirtualEngine {
    fun attachBase(context: Context)
    fun onAppCreate()
    fun startAdmin(): Boolean
    fun listInstalledPackages(userId: Int = 0): Set<String>
    fun installPackage(
        hostPackage: String,
        apkPath: String,
        replaceExisting: Boolean = false,
        userId: Int = 0
    ): CloneResult

    fun uninstallPackage(guestPackage: String, userId: Int = 0, reason: String = "uninstall")
    fun clearData(guestPackage: String, userId: Int = 0)
    fun forceStop(guestPackage: String, userId: Int = 0)
    fun getLaunchIntent(guestPackage: String, userId: Int = 0): Intent?
    suspend fun launchIntent(
        launchIntent: Intent,
        userId: Int = 0,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ): Int

    fun onProviderCreate(role: EngineProviderRole, context: Context?)
    fun callProvider(role: EngineProviderRole, method: String, arg: String?, extras: Bundle?): Bundle?
    fun rewriteProxyUri(uri: Uri): Uri?
    fun onAssistCreate(activity: Activity)
    fun onAssistSlotCreate(activity: Activity)
}
