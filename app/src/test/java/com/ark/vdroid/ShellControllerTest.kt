package com.ark.vdroid

import android.content.ContextWrapper
import android.content.Intent
import com.ark.vdroid.container.Container
import com.ark.vdroid.container.ContainerError
import com.ark.vdroid.container.ContainerEvent
import com.ark.vdroid.container.ContainerResult
import com.ark.vdroid.container.GuestApp
import com.ark.vdroid.container.HostPackageInfo
import com.ark.vdroid.container.InstallOptions
import com.ark.vdroid.container.InstallSource
import com.ark.vdroid.container.LaunchOptions
import com.ark.vdroid.container.ProfileId
import com.ark.vdroid.container.ProfileScope
import com.ark.vdroid.container.microg.MicroGFetcher
import com.ark.vdroid.container.microg.MicroGManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private class FakeAppProfileScope(override val id: ProfileId = ProfileId.DEFAULT) : ProfileScope {
    val installed = linkedSetOf<String>()
    val launched = mutableListOf<String>()

    override suspend fun listGuests(loadIcons: Boolean): ContainerResult<List<GuestApp>> =
        ContainerResult.Success(installed.map { GuestApp(it, id, it) })

    override suspend fun isInstalled(packageName: String): ContainerResult<Boolean> =
        ContainerResult.Success(packageName in installed)

    override suspend fun install(source: InstallSource, options: InstallOptions): ContainerResult<GuestApp> {
        val pkg = when (source) {
            is InstallSource.HostPackage -> source.packageName
            is InstallSource.ApkFile -> File(source.path).nameWithoutExtension
            is InstallSource.ApkUri -> "com.uri.app"
        }
        installed += pkg
        return ContainerResult.Success(GuestApp(pkg, id, pkg))
    }

    override suspend fun uninstall(packageName: String): ContainerResult<Unit> {
        installed -= packageName
        return ContainerResult.Success(Unit)
    }

    override suspend fun clearData(packageName: String): ContainerResult<Unit> = ContainerResult.Success(Unit)
    override suspend fun forceStop(packageName: String): ContainerResult<Unit> = ContainerResult.Success(Unit)
    override suspend fun getLaunchIntent(packageName: String): Intent? = Intent("android.intent.action.MAIN")
    override suspend fun launch(packageName: String, options: LaunchOptions): ContainerResult<Unit> {
        launched += packageName
        return ContainerResult.Success(Unit)
    }

    override suspend fun launchIntent(intent: Intent, options: LaunchOptions): ContainerResult<Unit> =
        ContainerResult.Success(Unit)
}

private class FakeAppContainer(private val profile: ProfileScope) : Container {
    private val _events = MutableSharedFlow<ContainerEvent>()
    override val events: SharedFlow<ContainerEvent> = _events.asSharedFlow()
    var startResult: ContainerResult<Unit> = ContainerResult.Success(Unit)

    override suspend fun start(): ContainerResult<Unit> = startResult
    override fun profile(id: ProfileId): ProfileScope = profile
    override suspend fun queryHostPackages(loadIcons: Boolean): List<HostPackageInfo> =
        listOf(HostPackageInfo("com.example.guest", "Guest"))
}

private class NoopMicroGFetcher : MicroGFetcher {
    override fun resolveLatestUrls(): Pair<String, String> = "" to ""
    override fun downloadFile(urlStr: String, dest: File, onPct: (Int) -> Unit) {}
}

class ShellControllerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ShellController initializes via Container and filters GMS packages from cloned list`() = runTest {
        val profile = FakeAppProfileScope().apply {
            installed += MicroGManager.PKG_GMS
            installed += "com.example.guest"
        }
        val container = FakeAppContainer(profile)
        val microG = MicroGManager(
            context = ContextWrapper(null),
            profile = profile,
            fetcher = NoopMicroGFetcher(),
            cacheRootDir = tempFolder.newFolder("microg")
        )
        val controller = ShellController(
            container = container,
            profile = profile,
            microG = microG,
            scope = CoroutineScope(Dispatchers.Unconfined)
        )

        controller.initialize()

        assertTrue(controller.state.value.engineReady)
        assertFalse(controller.state.value.loading)
        assertEquals(listOf("com.example.guest"), controller.state.value.clonedApps.map { it.packageName })
    }

    @Test
    fun `ShellController reports failure when Container start fails`() = runTest {
        val profile = FakeAppProfileScope()
        val container = FakeAppContainer(profile).apply {
            startResult = ContainerResult.Failure(ContainerError.AdminUnavailable("no admin"))
        }
        val microG = MicroGManager(
            context = ContextWrapper(null),
            profile = profile,
            fetcher = NoopMicroGFetcher(),
            cacheRootDir = tempFolder.newFolder("microg2")
        )
        val controller = ShellController(
            container = container,
            profile = profile,
            microG = microG,
            scope = CoroutineScope(Dispatchers.Unconfined)
        )

        controller.initialize()

        assertFalse(controller.state.value.engineReady)
        assertFalse(controller.state.value.loading)
        assertNull(controller.state.value.launchingApp)
    }
}
