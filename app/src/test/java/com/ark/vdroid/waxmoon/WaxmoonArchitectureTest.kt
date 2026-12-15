package com.ark.vdroid.waxmoon

import android.content.Context
import android.content.Intent
import com.ark.vdroid.waxmoon.engine.AppEntry
import com.ark.vdroid.waxmoon.engine.CloneResult
import com.ark.vdroid.waxmoon.engine.HostPackageSource
import com.ark.vdroid.waxmoon.engine.MicroGFetcher
import com.ark.vdroid.waxmoon.engine.MicroGManager
import com.ark.vdroid.waxmoon.engine.ProcessReservation
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import com.ark.vdroid.waxmoon.engine.WaxmoonRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private class FakeVirtualEngine : VirtualEngine {
    var startAdminCalls = 0
    var adminResult = true
    val installed = linkedSetOf<String>()
    val installCalls = mutableListOf<Triple<String, Boolean, Int>>()
    val uninstallCalls = mutableListOf<Triple<String, Int, String>>()
    val forceStopCalls = mutableListOf<String>()
    val clearDataCalls = mutableListOf<String>()
    var nextInstallResult = CloneResult(true, 1, "ok")

    override fun attachBase(context: Context) {}
    override fun onAppCreate() {}

    override fun startAdmin(): Boolean {
        startAdminCalls++
        return adminResult
    }

    override fun listInstalledPackages(userId: Int): Set<String> = installed.toSet()

    override fun installPackage(
        hostPackage: String,
        apkPath: String,
        replaceExisting: Boolean,
        userId: Int
    ): CloneResult {
        installCalls += Triple(apkPath, replaceExisting, userId)
        if (nextInstallResult.success) {
            if (apkPath.contains("gms")) installed += WaxmoonRepository.PKG_GMS
            if (apkPath.contains("vending")) installed += WaxmoonRepository.PKG_VENDING
            if (apkPath.contains("gsf")) installed += WaxmoonRepository.PKG_GSF
        }
        return nextInstallResult
    }

    override fun uninstallPackage(guestPackage: String, userId: Int, reason: String) {
        uninstallCalls += Triple(guestPackage, userId, reason)
        installed -= guestPackage
    }

    override fun clearData(guestPackage: String, userId: Int) {
        clearDataCalls += guestPackage
    }

    override fun forceStop(guestPackage: String, userId: Int) {
        forceStopCalls += guestPackage
    }

    override fun getLaunchIntent(guestPackage: String, userId: Int): Intent? = null
    override suspend fun reserveProcess(userId: Int, launchIntent: Intent): ProcessReservation? = null
    override fun launchIntent(launchIntent: Intent, userId: Int): Int = 0
}

private class FakeHostPackageSource(
    override val dataRootDir: File,
    private val apks: Map<String, String> = emptyMap(),
    private val launchable: List<String> = emptyList()
) : HostPackageSource {
    override val hostPackageName: String = "com.ark.vdroid.waxmoon"
    override fun resolveApkPath(packageName: String): String? = apks[packageName]
    override fun queryLaunchablePackages(): List<String> = launchable
    override fun resolveAppEntry(packageName: String): AppEntry =
        AppEntry(packageName = packageName, label = packageName.substringAfterLast('.'), icon = null)
}

private class FakeMicroGFetcher : MicroGFetcher {
    var downloadCalls = 0
    override fun resolveLatestUrls(): Pair<String, String> =
        "https://example.test/gms.apk" to "https://example.test/vending.apk"

    override fun downloadFile(urlStr: String, dest: File, onPct: (Int) -> Unit) {
        downloadCalls++
        dest.parentFile?.mkdirs()
        dest.writeBytes(ByteArray(1024))
        onPct(100)
    }
}

class WaxmoonArchitectureTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun repository_ensureAdminReady_isIdempotent() {
        val engine = FakeVirtualEngine()
        val repo = WaxmoonRepository(engine, FakeHostPackageSource(tempFolder.root))

        assertTrue(repo.ensureAdminReady())
        assertTrue(repo.ensureAdminReady())
        assertEquals(1, engine.startAdminCalls)
    }

    @Test
    fun repository_listClonedApps_filtersGmsAndSortsByLabel() {
        val engine = FakeVirtualEngine().apply {
            installed += listOf(
                WaxmoonRepository.PKG_GMS,
                WaxmoonRepository.PKG_VENDING,
                "com.example.zeta",
                "com.example.alpha"
            )
        }
        val repo = WaxmoonRepository(engine, FakeHostPackageSource(tempFolder.root))

        val cloned = repo.listClonedApps()
        assertEquals(listOf("com.example.alpha", "com.example.zeta"), cloned.map { it.packageName })
    }

    @Test
    fun repository_cloneApp_failsCleanlyWhenMissingOnHost() {
        val engine = FakeVirtualEngine()
        val repo = WaxmoonRepository(engine, FakeHostPackageSource(tempFolder.root))

        val res = repo.cloneApp("com.missing.app")
        assertFalse(res.success)
        assertTrue(engine.installCalls.isEmpty())
    }

    @Test
    fun microGManager_installsAndUpdatesStatus() = runBlocking {
        val dataRoot = tempFolder.newFolder("data")
        File(dataRoot, "rootfs/data/app-0").mkdirs()
        val microgDir = tempFolder.newFolder("microg")
        val engine = FakeVirtualEngine().apply {
            installed += WaxmoonRepository.PKG_GMS
        }
        val host = FakeHostPackageSource(
            dataRootDir = dataRoot,
            apks = mapOf(WaxmoonRepository.PKG_GSF to "/system/priv-app/gsf.apk")
        )
        val repo = WaxmoonRepository(engine, host)
        val fetcher = FakeMicroGFetcher()
        val manager = MicroGManager(
            repo,
            microgDir,
            fetcher
        )

        val progress = mutableListOf<String>()
        val result = manager.installMicroG(onProgress = { progress += it })

        assertTrue(result.isSuccess)
        assertEquals(2, fetcher.downloadCalls)
        assertTrue(File(microgDir, "installed.flag").exists())

        val status = manager.getStatus()
        assertTrue(status.gmsInstalled)
        assertTrue(status.vendingInstalled)
        assertTrue(status.gsfInstalled)
        assertTrue(status.isMicroG)
        assertTrue(progress.isNotEmpty())
    }

    @Test
    fun shellController_openAndDismissPickerManagesInstallableApps() = runBlocking {
        val dataRoot = tempFolder.newFolder("data2")
        val microgDir = tempFolder.newFolder("microg2")
        val engine = FakeVirtualEngine().apply {
            installed += "com.example.cloned"
        }
        val host = FakeHostPackageSource(
            dataRootDir = dataRoot,
            apks = mapOf("com.example.newapp" to "/data/app/newapp.apk"),
            launchable = listOf("com.example.newapp")
        )
        val repo = WaxmoonRepository(engine, host)
        val manager = MicroGManager(
            repo,
            microgDir,
            FakeMicroGFetcher()
        )
        val controller = ShellController(
            repo,
            manager,
            kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined
        )

        controller.initialize()
        assertTrue(controller.state.value.engineReady)
        assertEquals(listOf("com.example.cloned"), controller.state.value.clonedApps.map { it.packageName })

        controller.openPicker()
        assertTrue(controller.state.value.showPicker)
        assertEquals(1, controller.state.value.installableApps.size)

        controller.dismissPicker()
        assertFalse(controller.state.value.showPicker)
        assertTrue(controller.state.value.installableApps.isEmpty())
    }

    @Test
    fun persistentLog_prunesExpiredFilesByTtl() {
        val dir = tempFolder.newFolder("logs")
        val now = 1_000_000_000L
        val ttl = 24L * 60 * 60 * 1000L

        val expired = File(dir, "waxmoon-old.log").apply {
            writeText("old")
            setLastModified(now - ttl - 1000L)
        }
        val fresh = File(dir, "waxmoon-new.log").apply {
            writeText("new")
            setLastModified(now - 1000L)
        }

        com.ark.vdroid.waxmoon.engine.PersistentLog.pruneExpired(dir, now, ttl)

        assertFalse(expired.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun gmsSignatureSpoof_ignoresNonGmsPackagesSafely() {
        val info = android.content.pm.PackageInfo().apply {
            packageName = "com.example.other"
        }
        com.ark.vdroid.waxmoon.engine.GmsSignatureSpoof.applyToPackageInfo(info)
        assertEquals("com.example.other", info.packageName)
        assertEquals(null, com.ark.vdroid.waxmoon.engine.GmsSignatureSpoof.matchesCertificate("com.example.other", ByteArray(4), 1))
    }
}
