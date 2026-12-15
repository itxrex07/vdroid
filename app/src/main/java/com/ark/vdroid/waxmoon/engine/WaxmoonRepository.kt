package com.ark.vdroid.waxmoon.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class AppEntry(
    val packageName: String,
    val label: String,
    val icon: Drawable?
)

interface HostPackageSource {
    val hostPackageName: String
    val dataRootDir: File
    fun resolveApkPath(packageName: String): String?
    fun queryLaunchablePackages(): List<String>
    fun resolveAppEntry(packageName: String): AppEntry
}

class AndroidHostPackageSource(context: Context) : HostPackageSource {
    private val appContext = context.applicationContext
    private val pm: PackageManager = appContext.packageManager

    override val hostPackageName: String = appContext.packageName
    override val dataRootDir: File = appContext.dataDir

    override fun resolveApkPath(packageName: String): String? {
        val appInfo = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull() ?: return null
        return if (!appInfo.splitSourceDirs.isNullOrEmpty()) {
            File(appInfo.sourceDir).parent ?: appInfo.sourceDir
        } else {
            appInfo.sourceDir
        }
    }

    override fun queryLaunchablePackages(): List<String> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        return resolved.asSequence()
            .mapNotNull { it.activityInfo?.packageName }
            .filter { it != hostPackageName }
            .distinct()
            .toList()
    }

    override fun resolveAppEntry(packageName: String): AppEntry {
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            AppEntry(
                packageName = packageName,
                label = pm.getApplicationLabel(info).toString(),
                icon = pm.getApplicationIcon(info)
            )
        } catch (_: Exception) {
            AppEntry(packageName = packageName, label = packageName, icon = null)
        }
    }
}

class WaxmoonRepository(
    private val engine: VirtualEngine,
    private val hostPackages: HostPackageSource,
    private val attachEngine: () -> Unit = {},
    private val transactIpcReq: (IBinder) -> Unit = ::defaultTransactIpcReq
) {
    private val adminLock = Any()
    private val gmsLock = Any()

    @Volatile
    private var adminReady = false

    @Volatile
    private var gmsReady = false

    fun ensureAdminReady(): Boolean {
        attachEngine()
        if (adminReady) return true
        synchronized(adminLock) {
            if (adminReady) return true
            val ok = engine.startAdmin()
            if (ok) adminReady = true
            PersistentLog.i(TAG, "ensureAdminReady -> $ok")
            return ok
        }
    }

    fun ensureGmsReady(userId: Int = 0) {
        if (gmsReady) return
        ensureAdminReady()
        synchronized(gmsLock) {
            if (gmsReady) return
            val installed = engine.listInstalledPackages(userId)
            for (pkg in GMS_PACKAGES) {
                if (pkg in installed) continue
                val apkPath = hostPackages.resolveApkPath(pkg) ?: continue
                val res = engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting = false, userId = userId)
                Log.i(TAG, "ensureGmsReady($pkg) -> $res")
            }
            gmsReady = true
        }
    }

    fun installedPackages(userId: Int = 0): Set<String> {
        ensureAdminReady()
        return engine.listInstalledPackages(userId)
    }

    fun hasUserAppDataDir(userId: Int = 0): Boolean =
        File(hostPackages.dataRootDir, "rootfs/data/app-$userId").exists()

    fun listClonedApps(userId: Int = 0): List<AppEntry> {
        return installedPackages(userId)
            .asSequence()
            .filter { it !in GMS_PACKAGE_SET }
            .distinct()
            .map { pkg -> hostPackages.resolveAppEntry(pkg) }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    fun listInstallableApps(): List<AppEntry> {
        return hostPackages.queryLaunchablePackages()
            .asSequence()
            .map { pkg -> hostPackages.resolveAppEntry(pkg) }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    fun cloneApp(guestPackage: String, userId: Int = 0): CloneResult {
        ensureAdminReady()
        val apkPath = hostPackages.resolveApkPath(guestPackage)
            ?: return CloneResult(false, -110, "Package not found: $guestPackage")
        val result = engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting = false, userId = userId)
        PersistentLog.i(TAG, "cloneApp($guestPackage) -> code=${result.code} msg=${result.message}")
        return result
    }

    fun installApk(apkPath: String, replaceExisting: Boolean, userId: Int = 0): CloneResult {
        ensureAdminReady()
        return engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting, userId)
    }

    fun cloneHostPackageIfPresent(guestPackage: String, userId: Int = 0, replaceExisting: Boolean = false): CloneResult? {
        ensureAdminReady()
        val apkPath = hostPackages.resolveApkPath(guestPackage) ?: return null
        return engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting = replaceExisting, userId = userId)
    }

    fun markGmsReady() {
        gmsReady = true
    }

    suspend fun launchApp(
        guestPackage: String,
        userId: Int = 0,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ): Result<Int> = runCatching {
        val intent = withContext(Dispatchers.IO) {
            ensureAdminReady()
            ensureGmsReady(userId)
            engine.getLaunchIntent(guestPackage, userId)
                ?: error("No launch intent for $guestPackage")
        }
        launchIntent(intent, guestPackage, userId, launchAssist).getOrThrow()
    }

    suspend fun launchIntent(
        launchIntent: Intent,
        label: String = launchIntent.component?.packageName ?: "intent",
        userId: Int = 0,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ): Result<Int> = runCatching {
        withContext(Dispatchers.IO) {
            ensureAdminReady()
        }

        if (launchAssist != null) {
            val reservation = withContext(Dispatchers.IO) {
                engine.reserveProcess(userId, launchIntent)
            }
            PersistentLog.i(
                TAG,
                "reserveProc($label) slave=${reservation?.slavePackage} pidIndex=${reservation?.pidIndex} startSeq=${reservation?.startSeq}"
            )
            if (reservation != null &&
                reservation.slavePackage.isNotEmpty() &&
                reservation.pidIndex >= 0 &&
                reservation.startSeq >= 0
            ) {
                val assistIntent = Intent()
                    .setClassName(reservation.slavePackage, "org.waxmoon.play.proxy.AssistActivity\$P${reservation.pidIndex}")
                    .putExtra("reserveProc", true)
                launchAssist(assistIntent)
                reservation.ipcReq?.let { ipcReq ->
                    withContext(Dispatchers.IO) {
                        transactIpcReq(ipcReq)
                    }
                }
            }
        }

        val slot = withContext(Dispatchers.IO) {
            engine.launchIntent(launchIntent, userId)
        }
        PersistentLog.i(TAG, "launchApp($label) -> slot=$slot")
        if (slot < 0) error("Engine launch failed with status $slot")
        slot
    }

    fun forceStop(guestPackage: String, userId: Int = 0) {
        ensureAdminReady()
        engine.forceStop(guestPackage, userId)
    }

    fun clearData(guestPackage: String, userId: Int = 0) {
        ensureAdminReady()
        engine.clearData(guestPackage, userId)
    }

    fun uninstallApp(guestPackage: String, userId: Int = 0, reason: String = "uninstall"): Boolean {
        ensureAdminReady()
        engine.uninstallPackage(guestPackage, userId, reason)
        return true
    }

    companion object {
        private const val TAG = "WaxmoonRepo"
        const val PKG_GSF = "com.google.android.gsf"
        const val PKG_GMS = "com.google.android.gms"
        const val PKG_VENDING = "com.android.vending"

        val GMS_PACKAGES = listOf(PKG_GSF, PKG_GMS, PKG_VENDING)
        private val GMS_PACKAGE_SET = GMS_PACKAGES.toSet()

        @Volatile
        private var sharedInstance: WaxmoonRepository? = null

        fun getInstance(context: Context): WaxmoonRepository {
            sharedInstance?.let { return it }
            return synchronized(this) {
                sharedInstance ?: WaxmoonRepository(
                    engine = DexWaxmoonEngine,
                    hostPackages = AndroidHostPackageSource(context),
                    attachEngine = {
                        val appCtx = context.applicationContext
                        DexWaxmoonEngine.attachBase(appCtx)
                        DexWaxmoonEngine.onAppCreate()
                    }
                ).also { sharedInstance = it }
            }
        }

        private fun defaultTransactIpcReq(ipcReq: IBinder) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("ipc.hip.request")
                if (ipcReq.transact(3, data, reply, 0)) {
                    reply.readException()
                }
            } catch (e: Exception) {
                Log.w(TAG, "ipcReq transact(3) failed: ${e.message}")
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }
}
