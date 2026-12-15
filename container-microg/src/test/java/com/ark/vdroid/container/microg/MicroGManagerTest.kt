package com.ark.vdroid.container.microg

import android.content.Context
import android.content.Intent
import com.ark.vdroid.container.ContainerError
import com.ark.vdroid.container.ContainerResult
import com.ark.vdroid.container.GuestApp
import com.ark.vdroid.container.InstallOptions
import com.ark.vdroid.container.InstallSource
import com.ark.vdroid.container.LaunchOptions
import com.ark.vdroid.container.ProfileId
import com.ark.vdroid.container.ProfileScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private class FakeProfileScope(override val id: ProfileId = ProfileId.DEFAULT) : ProfileScope {
    val installed = linkedSetOf<String>()
    val launchedIntents = mutableListOf<Intent>()

    override suspend fun listGuests(loadIcons: Boolean): ContainerResult<List<GuestApp>> =
        ContainerResult.Success(installed.map { GuestApp(it, id) })

    override suspend fun isInstalled(packageName: String): ContainerResult<Boolean> =
        ContainerResult.Success(packageName in installed)

    override suspend fun install(source: InstallSource, options: InstallOptions): ContainerResult<GuestApp> {
        val pkg = when (source) {
            is InstallSource.HostPackage -> source.packageName
            is InstallSource.ApkFile -> {
                if (source.path.contains("/gms/")) MicroGManager.PKG_GMS
                else if (source.path.contains("/vending/")) MicroGManager.PKG_VENDING
                else "com.unknown.apk"
            }
            is InstallSource.ApkUri -> "com.unknown.uri"
        }
        installed.add(pkg)
        return ContainerResult.Success(GuestApp(pkg, id))
    }

    override suspend fun uninstall(packageName: String): ContainerResult<Unit> {
        installed.remove(packageName)
        return ContainerResult.Success(Unit)
    }

    override suspend fun clearData(packageName: String): ContainerResult<Unit> = ContainerResult.Success(Unit)
    override suspend fun forceStop(packageName: String): ContainerResult<Unit> = ContainerResult.Success(Unit)
    override suspend fun getLaunchIntent(packageName: String): Intent? = null
    override suspend fun launch(packageName: String, options: LaunchOptions): ContainerResult<Unit> =
        ContainerResult.Failure(ContainerError.PackageNotFound(packageName))

    override suspend fun launchIntent(intent: Intent, options: LaunchOptions): ContainerResult<Unit> {
        launchedIntents += intent
        return ContainerResult.Success(Unit)
    }
}

private class FakeMicroGFetcher : MicroGFetcher {
    override fun resolveLatestUrls(): Pair<String, String> =
        "https://example.invalid/gms.apk" to "https://example.invalid/vending.apk"

    override fun downloadFile(urlStr: String, dest: File, onPct: (Int) -> Unit) {
        dest.parentFile?.mkdirs()
        dest.writeBytes(ByteArray(12_000_000) { 1 })
        onPct(100)
    }
}

class MicroGManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `install sets microG marker and installHostPlayStore clears it`() = runTest {
        val profile = FakeProfileScope()
        val cacheDir = tempFolder.newFolder("microg-cache")
        val mockCtx = android.content.ContextWrapper(null)
        val manager = MicroGManager(
            context = mockCtx,
            profile = profile,
            fetcher = FakeMicroGFetcher(),
            cacheRootDir = cacheDir
        )

        val before = (manager.status() as ContainerResult.Success).value
        assertFalse(before.isMicroG)

        val installRes = manager.install()
        assertTrue(installRes.isSuccess)
        val after = (manager.status() as ContainerResult.Success).value
        assertTrue(after.isMicroG)
        assertTrue(after.gmsInstalled)
        assertTrue(after.vendingInstalled)

        val playRes = manager.installHostPlayStore()
        assertTrue(playRes.isSuccess)
        val restored = (manager.status() as ContainerResult.Success).value
        assertFalse(restored.isMicroG)
        assertTrue(restored.vendingInstalled)
    }
}
