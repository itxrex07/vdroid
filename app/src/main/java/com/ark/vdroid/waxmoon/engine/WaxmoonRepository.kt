package com.ark.vdroid.waxmoon.engine

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Deep virtual-space module owning admin readiness, app lifecycle, GMS readiness, and microG/Play Store switching.
 */
class WaxmoonRepository(
    private val engine: VirtualEngine,
    private val hostPackages: HostPackageSource,
    private val microGCacheDir: File = File(hostPackages.dataRootDir, "files/microg"),
    private val microGFetcher: MicroGFetcher = HttpMicroGFetcher(),
    private val attachEngine: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val adminLock = Any()
    private val gmsLock = Any()
    private val microGMutex = Mutex()

    @Volatile
    private var adminReady = false

    @Volatile
    private var gmsReady = false

    fun ensureAdminReady(): Boolean {
        if (adminReady) return true
        synchronized(adminLock) {
            if (adminReady) return true
            attachEngine()
            val ok = engine.startAdmin()
            if (ok) adminReady = true
            PersistentLog.i(TAG, "ensureAdminReady -> $ok")
            return ok
        }
    }

    fun ensureGmsReady(userId: Int = 0) {
        if (gmsReady) return
        if (!ensureAdminReady()) return
        synchronized(gmsLock) {
            if (gmsReady) return
            val installed = engine.listInstalledPackages(userId)
            var allOk = true
            for (pkg in GMS_PACKAGES) {
                if (pkg in installed) continue
                val apkPath = hostPackages.resolveApkPath(pkg)
                if (apkPath == null) {
                    allOk = false
                    continue
                }
                val res = engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting = false, userId = userId)
                PersistentLog.i(TAG, "ensureGmsReady($pkg) -> $res")
                if (!res.success) allOk = false
            }
            if (allOk) gmsReady = true
        }
    }

    private fun requireAdminReady() {
        if (!ensureAdminReady()) error("Admin engine failed to start")
    }

    fun listClonedApps(userId: Int = 0): List<AppEntry> {
        requireAdminReady()
        return engine.listInstalledPackages(userId)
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
            .map { pkg -> hostPackages.resolveAppEntry(pkg, loadIcon = false) }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    fun cloneApp(guestPackage: String, userId: Int = 0): CloneResult {
        if (!ensureAdminReady()) return CloneResult(false, -111, "Admin engine failed to start")
        val apkPath = hostPackages.resolveApkPath(guestPackage)
            ?: return CloneResult(false, -110, "Package not found: $guestPackage")
        val result = engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting = false, userId = userId)
        PersistentLog.i(TAG, "cloneApp($guestPackage) -> code=${result.code} msg=${result.message}")
        return result
    }

    fun getMicroGStatus(userId: Int = 0): MicroGStatus {
        requireAdminReady()
        val installed = engine.listInstalledPackages(userId)
        val hasMicroGMarker = File(microGCacheDir, "installed.flag").exists() &&
            File(hostPackages.dataRootDir, "rootfs/data/app-$userId").exists()
        return MicroGStatus(
            gmsInstalled = PKG_GMS in installed,
            vendingInstalled = PKG_VENDING in installed,
            gsfInstalled = PKG_GSF in installed,
            isMicroG = hasMicroGMarker && PKG_GMS in installed
        )
    }

    suspend fun installMicroG(
        userId: Int = 0,
        forceDownload: Boolean = false,
        onProgress: (String) -> Unit
    ): Result<Unit> = runCatching {
        microGMutex.withLock {
            withContext(ioDispatcher) {
                requireAdminReady()
                microGCacheDir.mkdirs()

                onProgress("Fetching latest microG release...")
                val (gmsUrl, vendingUrl) = microGFetcher.resolveLatestUrls()
                PersistentLog.i(TAG, "Resolved microG URLs: gms=$gmsUrl vending=$vendingUrl")

                val gmsApk = File(File(microGCacheDir, "gms").apply { mkdirs() }, "base.apk")
                val vendingApk = File(File(microGCacheDir, "vending").apply { mkdirs() }, "base.apk")

                if (forceDownload || !gmsApk.exists() || gmsApk.length() < 10_000_000L) {
                    microGFetcher.downloadFile(gmsUrl, gmsApk) { pct ->
                        onProgress("Downloading microG Services ($pct%)...")
                    }
                }
                if (forceDownload || !vendingApk.exists() || vendingApk.length() < 100_000L) {
                    microGFetcher.downloadFile(vendingUrl, vendingApk) { pct ->
                        onProgress("Downloading microG Companion ($pct%)...")
                    }
                }

                File(microGCacheDir, "installed.flag").delete()
                onProgress("Installing microG Services into virtual space...")
                engine.uninstallPackage(PKG_GMS, userId, reason = "microg")
                engine.uninstallPackage(PKG_VENDING, userId, reason = "microg")

                val gmsRes = engine.installPackage(hostPackages.hostPackageName, gmsApk.absolutePath, replaceExisting = true, userId = userId)
                PersistentLog.i(TAG, "install microG gms -> $gmsRes")
                if (!gmsRes.success) {
                    error("microG Services install failed: ${gmsRes.message}")
                }

                onProgress("Installing microG Companion (FakeStore)...")
                val vendRes = engine.installPackage(hostPackages.hostPackageName, vendingApk.absolutePath, replaceExisting = true, userId = userId)
                PersistentLog.i(TAG, "install microG vending -> $vendRes")
                if (!vendRes.success) {
                    error("microG Companion install failed: ${vendRes.message}")
                }

                // Ensure GSF entry exists if host provides it so Waxmoon's b2.d() enables GMS/PairIP flags.
                if (PKG_GSF !in engine.listInstalledPackages(userId)) {
                    val gsfPath = hostPackages.resolveApkPath(PKG_GSF)
                    if (gsfPath != null) {
                        val gsfRes = engine.installPackage(hostPackages.hostPackageName, gsfPath, replaceExisting = false, userId = userId)
                        PersistentLog.i(TAG, "install host gsf -> $gsfRes")
                    }
                }

                File(microGCacheDir, "installed.flag").writeText("1")
                gmsReady = true
                onProgress("microG ready")
            }
        }
    }

    suspend fun installHostPlayStore(
        userId: Int = 0,
        onProgress: (String) -> Unit
    ): Result<Unit> = runCatching {
        microGMutex.withLock {
            withContext(ioDispatcher) {
                requireAdminReady()
                onProgress("Removing microG Companion...")
                engine.uninstallPackage(PKG_VENDING, userId, reason = "playstore")
                File(microGCacheDir, "installed.flag").delete()
                onProgress("Installing Play Store from device...")
                val apkPath = hostPackages.resolveApkPath(PKG_VENDING)
                    ?: error("Play Store is not installed on this device")
                val res = engine.installPackage(hostPackages.hostPackageName, apkPath, replaceExisting = true, userId = userId)
                PersistentLog.i(TAG, "install host Play Store -> $res")
                if (!res.success) error("Play Store install failed: ${res.message}")
                gmsReady = true
                onProgress("Play Store ready")
            }
        }
    }

    suspend fun launchApp(
        guestPackage: String,
        userId: Int = 0,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ): Result<Int> = runCatching {
        val intent = withContext(ioDispatcher) {
            requireAdminReady()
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
        withContext(ioDispatcher) {
            requireAdminReady()
        }
        val slot = engine.launchIntent(launchIntent, userId, launchAssist)
        PersistentLog.i(TAG, "launchApp($label) -> slot=$slot")
        if (slot < 0) error("Engine launch failed with status $slot")
        slot
    }

    fun forceStop(guestPackage: String, userId: Int = 0) {
        requireAdminReady()
        engine.forceStop(guestPackage, userId)
    }

    fun clearData(guestPackage: String, userId: Int = 0) {
        requireAdminReady()
        engine.clearData(guestPackage, userId)
    }

    fun uninstallApp(guestPackage: String, userId: Int = 0, reason: String = "uninstall"): Boolean {
        requireAdminReady()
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
            val appCtx = context.applicationContext
            return synchronized(this) {
                sharedInstance ?: WaxmoonRepository(
                    engine = DexWaxmoonEngine,
                    hostPackages = AndroidHostPackageSource(appCtx),
                    microGCacheDir = File(appCtx.filesDir, "microg"),
                    attachEngine = {
                        DexWaxmoonEngine.attachBase(appCtx)
                        DexWaxmoonEngine.onAppCreate()
                    }
                ).also { sharedInstance = it }
            }
        }

        fun microGSettingsIntent(): Intent = Intent().setClassName(
            PKG_GMS,
            "org.microg.gms.ui.SettingsActivity"
        )

        fun googleLoginIntent(): Intent = Intent().setClassName(
            PKG_GMS,
            "org.microg.gms.auth.login.LoginActivity"
        )
    }
}
