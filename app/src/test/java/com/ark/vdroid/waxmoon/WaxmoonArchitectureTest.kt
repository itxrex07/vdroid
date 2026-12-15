package com.ark.vdroid.waxmoon

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.ark.vdroid.waxmoon.engine.AppEntry
import com.ark.vdroid.waxmoon.engine.CloneResult
import com.ark.vdroid.waxmoon.engine.EngineBootstrap
import com.ark.vdroid.waxmoon.engine.EngineProviderRole
import com.ark.vdroid.waxmoon.engine.GmsSignatureSpoof
import com.ark.vdroid.waxmoon.engine.HostPackageSource
import com.ark.vdroid.waxmoon.engine.MicroGFetcher
import com.ark.vdroid.waxmoon.engine.PersistentLog
import com.ark.vdroid.waxmoon.engine.ProxyGuestCompat
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import com.ark.vdroid.waxmoon.engine.WaxmoonRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class FakeVirtualEngine : VirtualEngine {
    var startAdminCalls = 0
    var adminResult = true
    val installed = linkedSetOf<String>()
    val installCalls = mutableListOf<Triple<String, Boolean, Int>>()
    val uninstallCalls = mutableListOf<Triple<String, Int, String>>()
    val forceStopCalls = mutableListOf<String>()
    val clearDataCalls = mutableListOf<String>()
    val launchCalls = mutableListOf<Pair<Intent, Int>>()
    var nextInstallResult = CloneResult(true, 1, "ok")
    var nextLaunchIntent: Intent? = Intent("android.intent.action.MAIN")
    var nextLaunchSlot: Int = 0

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

    override fun getLaunchIntent(guestPackage: String, userId: Int): Intent? = nextLaunchIntent

    override suspend fun launchIntent(
        launchIntent: Intent,
        userId: Int,
        launchAssist: (suspend (Intent) -> Unit)?
    ): Int {
        launchCalls += launchIntent to userId
        return nextLaunchSlot
    }

    override fun onProviderCreate(role: EngineProviderRole, context: Context?) {}
    override fun callProvider(role: EngineProviderRole, method: String, arg: String?, extras: Bundle?): Bundle? = null
    override fun rewriteProxyUri(uri: Uri): Uri? = null
    override fun onAssistCreate(activity: Activity) {}
    override fun onAssistSlotCreate(activity: Activity) {}
}

private class FakeHostPackageSource(
    override val dataRootDir: File,
    private val apks: Map<String, String> = emptyMap(),
    private val launchable: List<String> = emptyList()
) : HostPackageSource {
    override val hostPackageName: String = "com.ark.vdroid.waxmoon"
    override fun resolveApkPath(packageName: String): String? = apks[packageName]
    override fun queryLaunchablePackages(): List<String> = launchable
    override fun resolveAppEntry(packageName: String, loadIcon: Boolean): AppEntry =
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
    fun repository_launchApp_delegatesLaunchThroughVirtualEngineSeam() = runBlocking {
        val engine = FakeVirtualEngine().apply {
            installed += WaxmoonRepository.GMS_PACKAGES
            nextLaunchSlot = 3
        }
        val repo = WaxmoonRepository(engine, FakeHostPackageSource(tempFolder.root))

        val res = repo.launchApp("com.example.app")
        assertTrue(res.isSuccess)
        assertEquals(3, res.getOrNull())
        assertEquals(1, engine.launchCalls.size)
    }

    @Test
    fun repository_installMicroG_andUpdatesStatus() = runBlocking {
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
        val fetcher = FakeMicroGFetcher()
        val repo = WaxmoonRepository(
            engine = engine,
            hostPackages = host,
            microGCacheDir = microgDir,
            microGFetcher = fetcher,
            ioDispatcher = Dispatchers.Unconfined
        )

        val progress = mutableListOf<String>()
        val result = repo.installMicroG(onProgress = { progress += it })

        assertTrue(result.isSuccess)
        assertEquals(2, fetcher.downloadCalls)
        assertTrue(File(microgDir, "installed.flag").exists())

        val status = repo.getMicroGStatus()
        assertTrue(status.gmsInstalled)
        assertTrue(status.vendingInstalled)
        assertTrue(status.gsfInstalled)
        assertTrue(status.isMicroG)
        assertTrue(progress.isNotEmpty())
    }

    @Test
    fun shellController_initialize_isIdempotentAndManagesPicker() = runBlocking {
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
        val repo = WaxmoonRepository(
            engine = engine,
            hostPackages = host,
            microGCacheDir = microgDir,
            microGFetcher = FakeMicroGFetcher(),
            ioDispatcher = Dispatchers.Unconfined
        )
        val controller = ShellController(
            repo,
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined
        )

        controller.initialize()
        controller.initialize()
        assertEquals(1, engine.startAdminCalls)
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

        PersistentLog.pruneExpired(dir, now, ttl)

        assertFalse(expired.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun gmsSignatureSpoof_ignoresNonGmsPackagesSafely() {
        val info = android.content.pm.PackageInfo().apply {
            packageName = "com.example.other"
        }
        GmsSignatureSpoof.applyToPackageInfo(info)
        assertEquals("com.example.other", info.packageName)
        assertEquals(null, GmsSignatureSpoof.matchesCertificate("com.example.other", ByteArray(4), 1))
    }

    @Test
    fun repository_ensureGmsReady_retriesAfterFailure() {
        val engine = FakeVirtualEngine().apply {
            nextInstallResult = CloneResult(false, -110, "disk full")
        }
        val host = FakeHostPackageSource(
            dataRootDir = tempFolder.root,
            apks = mapOf(WaxmoonRepository.PKG_GMS to "/system/priv-app/gms.apk")
        )
        val repo = WaxmoonRepository(engine, host)

        repo.ensureGmsReady()
        assertEquals(1, engine.installCalls.size)

        engine.nextInstallResult = CloneResult(true, 1, "ok")
        repo.ensureGmsReady()
        assertEquals(2, engine.installCalls.size)
        assertTrue(WaxmoonRepository.PKG_GMS in engine.installed)
    }

    @Test
    fun repository_forceDownloadRedownloadsExistingApks() = runBlocking {
        val dataRoot = tempFolder.newFolder("data3")
        File(dataRoot, "rootfs/data/app-0").mkdirs()
        val microgDir = tempFolder.newFolder("microg3")
        val engine = FakeVirtualEngine()
        val fetcher = FakeMicroGFetcher()
        val repo = WaxmoonRepository(
            engine = engine,
            hostPackages = FakeHostPackageSource(dataRoot),
            microGCacheDir = microgDir,
            microGFetcher = fetcher,
            ioDispatcher = Dispatchers.Unconfined
        )

        assertTrue(repo.installMicroG(onProgress = {}).isSuccess)
        assertEquals(2, fetcher.downloadCalls)

        assertTrue(repo.installMicroG(forceDownload = true, onProgress = {}).isSuccess)
        assertEquals(4, fetcher.downloadCalls)
    }

    @Test
    fun shellController_emitsErrorMessageWhenForceStopThrows() = runBlocking {
        val dataRoot = tempFolder.newFolder("data4")
        val throwingEngine = object : VirtualEngine by FakeVirtualEngine() {
            override fun startAdmin(): Boolean = true
            override fun listInstalledPackages(userId: Int): Set<String> = emptySet()
            override fun forceStop(guestPackage: String, userId: Int) {
                error("boom")
            }
        }
        val repo = WaxmoonRepository(throwingEngine, FakeHostPackageSource(dataRoot))
        val controller = ShellController(
            repo,
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined
        )

        val msgs = mutableListOf<String>()
        val job = launch(Dispatchers.Unconfined) {
            controller.messages.collect { msgs += it }
        }
        try {
            controller.forceStop(AppEntry("com.example.app", "App", null))
            assertTrue(msgs.any { it.contains("Stop failed: boom") })
        } finally {
            job.cancel()
        }
    }

    @Test
    fun repository_installHostPlayStore_clearsMicroGFlag() = runBlocking {
        val dataRoot = tempFolder.newFolder("data5")
        File(dataRoot, "rootfs/data/app-0").mkdirs()
        val microgDir = tempFolder.newFolder("microg5")
        val engine = FakeVirtualEngine()
        val host = FakeHostPackageSource(
            dataRootDir = dataRoot,
            apks = mapOf(WaxmoonRepository.PKG_VENDING to "/system/priv-app/Phonesky.apk")
        )
        val repo = WaxmoonRepository(
            engine = engine,
            hostPackages = host,
            microGCacheDir = microgDir,
            microGFetcher = FakeMicroGFetcher(),
            ioDispatcher = Dispatchers.Unconfined
        )

        assertTrue(repo.installMicroG(onProgress = {}).isSuccess)
        assertTrue(repo.getMicroGStatus().isMicroG)

        assertTrue(repo.installHostPlayStore(onProgress = {}).isSuccess)
        assertFalse(repo.getMicroGStatus().isMicroG)
        assertFalse(File(microgDir, "installed.flag").exists())
    }

    @Test
    fun repository_cloneApp_failsWhenAdminNotReady() {
        val engine = object : VirtualEngine by FakeVirtualEngine() {
            override fun startAdmin(): Boolean = false
        }
        val host = FakeHostPackageSource(
            dataRootDir = tempFolder.root,
            apks = mapOf("com.example.app" to "/data/app/example.apk")
        )
        val repo = WaxmoonRepository(engine, host)

        val res = repo.cloneApp("com.example.app")
        assertFalse(res.success)
        assertEquals(-111, res.code)
    }

    @Test
    fun shellController_cloneApp_resetsLoadingAndEmitsErrorOnThrow() = runBlocking {
        val dataRoot = tempFolder.newFolder("data6")
        val throwingEngine = object : VirtualEngine by FakeVirtualEngine() {
            override fun startAdmin(): Boolean = true
            override fun listInstalledPackages(userId: Int): Set<String> = emptySet()
            override fun installPackage(
                hostPackage: String,
                apkPath: String,
                replaceExisting: Boolean,
                userId: Int
            ): CloneResult {
                error("install boom")
            }
        }
        val host = FakeHostPackageSource(
            dataRootDir = dataRoot,
            apks = mapOf("com.example.app" to "/data/app/example.apk")
        )
        val repo = WaxmoonRepository(throwingEngine, host, ioDispatcher = Dispatchers.Unconfined)
        val controller = ShellController(
            repo,
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined
        )

        val msgs = mutableListOf<String>()
        val job = launch(Dispatchers.Unconfined) {
            controller.messages.collect { msgs += it }
        }
        try {
            controller.cloneApp(AppEntry("com.example.app", "Example", null))
            assertFalse(controller.state.value.loading)
            assertTrue(msgs.any { it.contains("Clone failed: install boom") })
        } finally {
            job.cancel()
        }
    }

    @Test
    fun engineBootstrap_extractLibs_filtersByAbiAndBlocksZipSlip() {
        val jar = tempFolder.newFile("engine.jar")
        ZipOutputStream(FileOutputStream(jar)).use { zos ->
            zos.putNextEntry(ZipEntry("lib/arm64-v8a/libtest.so"))
            zos.write(byteArrayOf(1, 2, 3))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("lib/armeabi-v7a/libtest.so"))
            zos.write(byteArrayOf(4, 5, 6))
            zos.closeEntry()
        }
        val outDir = tempFolder.newFolder("slot")
        EngineBootstrap.extractLibs(jar, outDir, "arm64-v8a")

        assertTrue(File(outDir, "lib/arm64-v8a/libtest.so").exists())
        assertFalse(File(outDir, "lib/armeabi-v7a/libtest.so").exists())

        val evilJar = tempFolder.newFile("evil.jar")
        ZipOutputStream(FileOutputStream(evilJar)).use { zos ->
            zos.putNextEntry(ZipEntry("lib/arm64-v8a/../../../escape.so"))
            zos.write(byteArrayOf(9))
            zos.closeEntry()
        }
        val evilOut = tempFolder.newFolder("evil_slot")
        var threw = false
        try {
            EngineBootstrap.extractLibs(evilJar, evilOut, "arm64-v8a")
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun engineBootstrap_xorDecrypt_decodesBytes() {
        val target = tempFolder.newFile("decoded.bin")
        val encrypted = byteArrayOf(0x40, 0x41, 0x42) // xor 1 -> 0x41, 0x40, 0x43
        EngineBootstrap.xorDecrypt(ByteArrayInputStream(encrypted), target)
        assertEquals(listOf<Byte>(0x41, 0x40, 0x43), target.readBytes().toList())
    }

    @Test
    fun proxyGuestCompat_parseCheckinAndroidId_extractsNumericId() {
        val xml = tempFolder.newFile("checkin.xml")
        xml.writeText("""<map><long name="androidId" value="389102938471" /></map>""")
        assertEquals("389102938471", ProxyGuestCompat.parseCheckinAndroidId(xml))
        assertNull(ProxyGuestCompat.parseCheckinAndroidId(File(tempFolder.root, "missing.xml")))
    }

    @Test
    fun shellController_launchApp_staysVisibleUntilHostStopped() = runBlocking {
        val engine = FakeVirtualEngine().apply {
            installed += WaxmoonRepository.GMS_PACKAGES
        }
        val repo = WaxmoonRepository(engine, FakeHostPackageSource(tempFolder.root))
        val controller = ShellController(
            repo = repo,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            postDispatchTimeoutMs = 5_000L
        )
        val app = AppEntry("com.example.app", "Example", null)

        controller.launchApp(app) {}
        assertEquals(app, controller.state.value.launchingApp)

        controller.onHostStopped()
        assertNull(controller.state.value.launchingApp)
    }

    @Test
    fun shellController_launchApp_clearsOverlayIfHostNeverStops() = runBlocking {
        val engine = FakeVirtualEngine().apply {
            installed += WaxmoonRepository.GMS_PACKAGES
        }
        val repo = WaxmoonRepository(engine, FakeHostPackageSource(tempFolder.root), ioDispatcher = Dispatchers.Unconfined)
        val controller = ShellController(
            repo = repo,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            postDispatchTimeoutMs = 50L
        )
        val msgs = mutableListOf<String>()
        val job = launch(Dispatchers.Unconfined) {
            controller.messages.collect { msgs += it }
        }
        try {
            controller.launchApp(AppEntry("com.example.silent", "SilentApp", null)) {}
            kotlinx.coroutines.delay(150L)
            assertNull(controller.state.value.launchingApp)
            assertTrue(msgs.any { it.contains("SilentApp did not open") })
        } finally {
            job.cancel()
        }
    }

    @Test
    fun shellController_launchApp_timesOutAndEmitsMessage() = runBlocking {
        val slowEngine = object : VirtualEngine by FakeVirtualEngine() {
            override fun startAdmin(): Boolean = true
            override fun listInstalledPackages(userId: Int): Set<String> = WaxmoonRepository.GMS_PACKAGES.toSet()
            override fun getLaunchIntent(guestPackage: String, userId: Int): Intent = Intent("android.intent.action.MAIN")
            override suspend fun launchIntent(
                launchIntent: Intent,
                userId: Int,
                launchAssist: (suspend (Intent) -> Unit)?
            ): Int {
                kotlinx.coroutines.delay(500L)
                return 0
            }
        }
        val repo = WaxmoonRepository(slowEngine, FakeHostPackageSource(tempFolder.root), ioDispatcher = Dispatchers.Unconfined)
        val controller = ShellController(
            repo = repo,
            scope = this,
            ioDispatcher = Dispatchers.Unconfined,
            launchTimeoutMs = 50L
        )
        val msgs = mutableListOf<String>()
        val job = launch(Dispatchers.Unconfined) {
            controller.messages.collect { msgs += it }
        }
        try {
            controller.launchApp(AppEntry("com.example.slow", "SlowApp", null)) {}
            kotlinx.coroutines.delay(150L)
            assertNull(controller.state.value.launchingApp)
            assertTrue(msgs.any { it.contains("Launch timed out for SlowApp") })
        } finally {
            job.cancel()
        }
    }

    @Test
    fun shellController_cancelLaunch_clearsLaunchingState() = runBlocking {
        val slowEngine = object : VirtualEngine by FakeVirtualEngine() {
            override fun startAdmin(): Boolean = true
            override fun listInstalledPackages(userId: Int): Set<String> = WaxmoonRepository.GMS_PACKAGES.toSet()
            override fun getLaunchIntent(guestPackage: String, userId: Int): Intent = Intent("android.intent.action.MAIN")
            override suspend fun launchIntent(
                launchIntent: Intent,
                userId: Int,
                launchAssist: (suspend (Intent) -> Unit)?
            ): Int {
                kotlinx.coroutines.delay(5_000L)
                return 0
            }
        }
        val repo = WaxmoonRepository(slowEngine, FakeHostPackageSource(tempFolder.root), ioDispatcher = Dispatchers.Unconfined)
        val controller = ShellController(
            repo = repo,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined
        )

        controller.launchApp(AppEntry("com.example.slow", "SlowApp", null)) {}
        assertEquals("com.example.slow", controller.state.value.launchingApp?.packageName)

        controller.cancelLaunch()
        assertNull(controller.state.value.launchingApp)
    }
}
