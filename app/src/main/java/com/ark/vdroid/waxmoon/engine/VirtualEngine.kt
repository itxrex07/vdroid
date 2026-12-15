package com.ark.vdroid.waxmoon.engine

import android.content.Context
import android.content.Intent
import android.os.IBinder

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

data class ProcessReservation(
    val slavePackage: String,
    val pidIndex: Int,
    val startSeq: Int,
    val ipcReq: IBinder?
)

/**
 * Typed seam in front of the obfuscated virtual-space runtime (`o.e.d`).
 * All opcode numbers, magic flags, and reflection details sit behind this interface.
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
    suspend fun reserveProcess(userId: Int, launchIntent: Intent): ProcessReservation?
    fun launchIntent(launchIntent: Intent, userId: Int = 0): Int
}
