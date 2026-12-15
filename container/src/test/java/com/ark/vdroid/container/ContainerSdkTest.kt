package com.ark.vdroid.container

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.ark.vdroid.waxmoon.engine.AppEntry
import com.ark.vdroid.waxmoon.engine.CloneResult
import com.ark.vdroid.waxmoon.engine.EngineBootstrap
import com.ark.vdroid.waxmoon.engine.EngineProviderRole
import com.ark.vdroid.waxmoon.engine.HostPackageSource
import com.ark.vdroid.waxmoon.engine.ProxyGuestCompat
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private class FakeEngine : VirtualEngine {
    var startAdminResult = true
    var startAdminCalls = 0
    val installedByProfile = mutableMapOf<Int, LinkedHashSet<String>>()
    var nextInstallResult = CloneResult(true, 1, "ok")
    var nextLaunchIntent: Intent? = Intent("android.intent.action.MAIN")
    var nextLaunchResult = 0

    override fun attachBase(context: Context) {}
    override fun onAppCreate() {}
    override fun startAdmin(): Boolean {
        startAdminCalls++
        return startAdminResult
    }

    override fun listInstalledPackages(userId: Int): Set<String> =
        installedByProfile[userId]?.toSet() ?: emptySet()

    override fun installPackage(
        hostPackage: String,
        apkPath: String,
        replaceExisting: Boolean,
        userId: Int
    ): CloneResult {
        if (nextInstallResult.success) {
            val pkg = File(apkPath).nameWithoutExtension
            installedByProfile.getOrPut(userId) { linkedSetOf() }.add(pkg)
        }
        return nextInstallResult
    }

    override fun uninstallPackage(guestPackage: String, userId: Int, reason: String) {
        installedByProfile[userId]?.remove(guestPackage)
    }

    override fun clearData(guestPackage: String, userId: Int) {}
    override fun forceStop(guestPackage: String, userId: Int) {}
    override fun getLaunchIntent(guestPackage: String, userId: Int): Intent? = nextLaunchIntent
    override suspend fun launchIntent(
        launchIntent: Intent,
        userId: Int,
        launchAssist: (suspend (Intent) -> Unit)?
    ): Int = nextLaunchResult

    override fun onProviderCreate(role: EngineProviderRole, context: Context?) {}
    override fun callProvider(role: EngineProviderRole, method: String, arg: String?, extras: Bundle?): Bundle? = null
    override fun rewriteProxyUri(uri: Uri): Uri? = null
    override fun onAssistCreate(activity: Activity) {}
    override fun onAssistSlotCreate(activity: Activity) {}
}

private class FakeHostPackages(private val root: File) : HostPackageSource {
    override val hostPackageName: String = "com.example.host"
    override val dataRootDir: File = root
    val apkPaths = mutableMapOf<String, String>()

    override fun resolveApkPath(packageName: String): String? = apkPaths[packageName]
    override fun queryLaunchablePackages(): List<String> = apkPaths.keys.toList()
    override fun resolveAppEntry(packageName: String, loadIcon: Boolean): AppEntry =
        AppEntry(packageName, packageName, null)
}

class ContainerSdkTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `isContainerProcessName detects all container worker suffixes`() {
        assertTrue(ContainerSdk.isContainerProcessName("com.example.host:admin"))
        assertTrue(ContainerSdk.isContainerProcessName("com.example.host:assist"))
        assertTrue(ContainerSdk.isContainerProcessName("com.example.host:tool"))
        assertTrue(ContainerSdk.isContainerProcessName("com.example.host:analyze.p0"))
        assertTrue(ContainerSdk.isContainerProcessName("com.example.host:proxy.p12"))

        assertFalse(ContainerSdk.isContainerProcessName("com.example.host"))
        assertFalse(ContainerSdk.isContainerProcessName("com.example.host:remote"))
        assertFalse(ContainerSdk.isContainerProcessName(""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ProfileId rejects negative values`() {
        ProfileId(-1)
    }

    @Test
    fun `ProxyGuestCompat matches configured host application class dynamically`() {
        assertTrue(ProxyGuestCompat.isHostApplication("com.example.MyApp", "com.example.MyApp"))
        assertFalse(ProxyGuestCompat.isHostApplication("com.guest.App", "com.example.MyApp"))
        assertFalse(ProxyGuestCompat.isHostApplication("com.example.MyApp", null))
        assertFalse(ProxyGuestCompat.isHostApplication(null, "com.example.MyApp"))
    }

    @Test
    fun `EngineBootstrap formatAssetStamp includes SDK version`() {
        val stamp = EngineBootstrap.formatAssetStamp("0.1.0", 42L, 123456L, "arm64-v8a")
        assertEquals("0.1.0_42_123456_arm64-v8a", stamp)
    }

    @Test
    fun `DefaultContainer start is idempotent and emits AdminReady`() = runTest {
        val engine = FakeEngine()
        val host = FakeHostPackages(tempFolder.newFolder("host"))
        val container = DefaultContainer(
            appContext = android.content.ContextWrapper(null),
            engine = engine,
            hostPackages = host
        )
        val events = mutableListOf<ContainerEvent>()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            container.events.take(1).toList(events)
        }

        assertTrue(container.start().isSuccess)
        assertTrue(container.start().isSuccess)
        assertEquals(1, engine.startAdminCalls)
        job.join()
        assertEquals(listOf(ContainerEvent.AdminReady), events)
    }
}
