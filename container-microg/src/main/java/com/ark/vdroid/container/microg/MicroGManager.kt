package com.ark.vdroid.container.microg

import android.content.Context
import android.content.Intent
import com.ark.vdroid.container.ContainerError
import com.ark.vdroid.container.ContainerResult
import com.ark.vdroid.container.InstallOptions
import com.ark.vdroid.container.InstallSource
import com.ark.vdroid.container.LaunchOptions
import com.ark.vdroid.container.ProfileScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Optional microG provisioning and GMS switching manager built purely on top of
 * `:container`'s public [ProfileScope] API.
 */
class MicroGManager(
    context: Context,
    private val profile: ProfileScope,
    private val fetcher: MicroGFetcher = GitHubMicroGFetcher(),
    private val cacheRootDir: File = File(context.applicationContext.filesDir, "vdroid-microg"),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    private fun profileFlagFile(): File = File(cacheRootDir, "profile-${profile.id.value}.flag")

    /**
     * Queries the current GMS / microG installation state inside [profile].
     */
    suspend fun status(): ContainerResult<MicroGStatus> {
        val gms = when (val r = profile.isInstalled(PKG_GMS)) {
            is ContainerResult.Success -> r.value
            is ContainerResult.Failure -> return r
        }
        val vending = when (val r = profile.isInstalled(PKG_VENDING)) {
            is ContainerResult.Success -> r.value
            is ContainerResult.Failure -> return r
        }
        val gsf = when (val r = profile.isInstalled(PKG_GSF)) {
            is ContainerResult.Success -> r.value
            is ContainerResult.Failure -> return r
        }
        val hasMarker = profileFlagFile().exists()
        return ContainerResult.Success(
            MicroGStatus(
                gmsInstalled = gms,
                vendingInstalled = vending,
                gsfInstalled = gsf,
                isMicroG = hasMarker && gms,
            )
        )
    }

    /**
     * Ensures Host GMS packages (when available) are provisioned into [profile].
     */
    suspend fun ensureHostGmsReady(): ContainerResult<Unit> {
        for (pkg in GMS_PACKAGES) {
            val installed = profile.isInstalled(pkg).getOrNull() ?: false
            if (installed) continue
            profile.install(InstallSource.HostPackage(pkg), InstallOptions(replaceExisting = false))
        }
        return ContainerResult.Success(Unit)
    }

    /**
     * Downloads (or reuses cached) microG Services + FakeStore APKs and installs them into [profile].
     */
    suspend fun install(
        forceDownload: Boolean = false,
        onProgress: (MicroGProgress) -> Unit = {},
    ): ContainerResult<Unit> = mutex.withLock {
        withContext(ioDispatcher) {
            runCatching {
                cacheRootDir.mkdirs()
                onProgress(MicroGProgress("Fetching latest microG release..."))
                val (gmsUrl, vendingUrl) = fetcher.resolveLatestUrls()

                val gmsApk = File(File(cacheRootDir, "gms").apply { mkdirs() }, "base.apk")
                val vendingApk = File(File(cacheRootDir, "vending").apply { mkdirs() }, "base.apk")

                if (forceDownload || !gmsApk.exists() || gmsApk.length() < 10_000_000L) {
                    fetcher.downloadFile(gmsUrl, gmsApk) { pct ->
                        onProgress(MicroGProgress("Downloading microG Services ($pct%)...", pct))
                    }
                }
                if (forceDownload || !vendingApk.exists() || vendingApk.length() < 100_000L) {
                    fetcher.downloadFile(vendingUrl, vendingApk) { pct ->
                        onProgress(MicroGProgress("Downloading microG Companion ($pct%)...", pct))
                    }
                }

                profileFlagFile().delete()
                onProgress(MicroGProgress("Installing microG Services into Container..."))
                profile.uninstall(PKG_GMS)
                profile.uninstall(PKG_VENDING)

                val gmsRes = profile.install(
                    InstallSource.ApkFile(gmsApk.absolutePath),
                    InstallOptions(replaceExisting = true)
                )
                if (gmsRes is ContainerResult.Failure) return@withContext gmsRes

                onProgress(MicroGProgress("Installing microG Companion (FakeStore)..."))
                val vendRes = profile.install(
                    InstallSource.ApkFile(vendingApk.absolutePath),
                    InstallOptions(replaceExisting = true)
                )
                if (vendRes is ContainerResult.Failure) return@withContext vendRes

                val hasGsf = profile.isInstalled(PKG_GSF).getOrNull() ?: false
                if (!hasGsf) {
                    profile.install(
                        InstallSource.HostPackage(PKG_GSF),
                        InstallOptions(replaceExisting = false)
                    )
                }

                profileFlagFile().writeText("1")
                onProgress(MicroGProgress("microG ready", 100))
                ContainerResult.Success(Unit)
            }.getOrElse { e ->
                ContainerResult.Failure(ContainerError.Internal("microG install failed: ${e.message}", e))
            }
        }
    }

    /**
     * Replaces microG Companion with the Host device's Play Store (`com.android.vending`).
     */
    suspend fun installHostPlayStore(
        onProgress: (MicroGProgress) -> Unit = {},
    ): ContainerResult<Unit> = mutex.withLock {
        withContext(ioDispatcher) {
            onProgress(MicroGProgress("Removing microG Companion..."))
            profile.uninstall(PKG_VENDING)
            profileFlagFile().delete()
            onProgress(MicroGProgress("Installing Play Store from device..."))
            when (val res = profile.install(InstallSource.HostPackage(PKG_VENDING), InstallOptions(replaceExisting = true))) {
                is ContainerResult.Success -> {
                    onProgress(MicroGProgress("Play Store ready", 100))
                    ContainerResult.Success(Unit)
                }
                is ContainerResult.Failure -> res
            }
        }
    }

    /**
     * Launches microG Settings inside [profile].
     */
    suspend fun launchSettings(options: LaunchOptions = LaunchOptions()): ContainerResult<Unit> =
        profile.launchIntent(microGSettingsIntent(), options)

    /**
     * Launches microG Google Account login inside [profile].
     */
    suspend fun launchGoogleLogin(options: LaunchOptions = LaunchOptions()): ContainerResult<Unit> =
        profile.launchIntent(googleLoginIntent(), options)

    companion object {
        const val PKG_GSF = "com.google.android.gsf"
        const val PKG_GMS = "com.google.android.gms"
        const val PKG_VENDING = "com.android.vending"

        val GMS_PACKAGES: List<String> = listOf(PKG_GSF, PKG_GMS, PKG_VENDING)
        val GMS_PACKAGE_SET: Set<String> = GMS_PACKAGES.toSet()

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

/** Convenience factory for creating a [MicroGManager] bound to this [ProfileScope]. */
fun ProfileScope.microG(
    context: Context,
    fetcher: MicroGFetcher = GitHubMicroGFetcher(),
): MicroGManager = MicroGManager(context = context, profile = this, fetcher = fetcher)
