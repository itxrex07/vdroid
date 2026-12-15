package com.ark.vdroid.container

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.ark.vdroid.waxmoon.engine.HostPackageSource
import com.ark.vdroid.waxmoon.engine.PersistentLog
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

internal class DefaultContainer(
    private val appContext: Context,
    private val engine: VirtualEngine,
    private val hostPackages: HostPackageSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Container {

    private val startMutex = Mutex()

    @Volatile
    private var adminReady = false

    private val _events = MutableSharedFlow<ContainerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<ContainerEvent> = _events.asSharedFlow()

    override suspend fun start(): ContainerResult<Unit> {
        if (adminReady) return ContainerResult.Success(Unit)
        return startMutex.withLock {
            if (adminReady) return@withLock ContainerResult.Success(Unit)
            withContext(ioDispatcher) {
                runCatching {
                    engine.attachBase(appContext)
                    engine.startAdmin()
                }.fold(
                    onSuccess = { ok ->
                        if (ok) {
                            adminReady = true
                            _events.tryEmit(ContainerEvent.AdminReady)
                            ContainerResult.Success(Unit)
                        } else {
                            ContainerResult.Failure(
                                ContainerError.AdminUnavailable("Admin service failed to start")
                            )
                        }
                    },
                    onFailure = { e ->
                        ContainerResult.Failure(
                            ContainerError.AdminUnavailable("Admin service threw: ${e.message}", e)
                        )
                    }
                )
            }
        }
    }

    override fun profile(id: ProfileId): ProfileScope = DefaultProfileScope(id)

    override suspend fun queryHostPackages(loadIcons: Boolean): List<HostPackageInfo> =
        withContext(ioDispatcher) {
            hostPackages.queryLaunchablePackages()
                .asSequence()
                .map { pkg ->
                    val entry = hostPackages.resolveAppEntry(pkg, loadIcon = loadIcons)
                    HostPackageInfo(
                        packageName = entry.packageName,
                        label = entry.label,
                        icon = entry.icon
                    )
                }
                .sortedBy { it.label.lowercase() }
                .toList()
        }

    private suspend fun <T> withAdmin(block: suspend () -> ContainerResult<T>): ContainerResult<T> {
        val started = start()
        if (started is ContainerResult.Failure) return started
        return block()
    }

    private fun stageUriToTempApk(uri: Uri): File? {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it) }?.takeIf { it.exists() }
        }
        val cacheDir = File(appContext.cacheDir, "vdroid_staged_apks").apply { mkdirs() }
        val tempFile = File.createTempFile("guest_", ".apk", cacheDir)
        return runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output -> input.copyTo(output) }
            } ?: return null
            tempFile
        }.getOrElse {
            tempFile.delete()
            null
        }
    }

    private inner class DefaultProfileScope(override val id: ProfileId) : ProfileScope {

        override suspend fun listGuests(loadIcons: Boolean): ContainerResult<List<GuestApp>> =
            withAdmin {
                withContext(ioDispatcher) {
                    runCatching {
                        engine.listInstalledPackages(id.value)
                            .asSequence()
                            .distinct()
                            .map { pkg ->
                                val entry = hostPackages.resolveAppEntry(pkg, loadIcon = loadIcons)
                                GuestApp(
                                    packageName = pkg,
                                    profileId = id,
                                    label = entry.label,
                                    icon = entry.icon
                                )
                            }
                            .sortedBy { it.label.lowercase() }
                            .toList()
                    }.fold(
                        onSuccess = { ContainerResult.Success(it) },
                        onFailure = { ContainerResult.Failure(ContainerError.Internal("listGuests failed", it)) }
                    )
                }
            }

        override suspend fun isInstalled(packageName: String): ContainerResult<Boolean> =
            withAdmin {
                withContext(ioDispatcher) {
                    runCatching {
                        packageName in engine.listInstalledPackages(id.value)
                    }.fold(
                        onSuccess = { ContainerResult.Success(it) },
                        onFailure = { ContainerResult.Failure(ContainerError.Internal("isInstalled failed", it)) }
                    )
                }
            }

        override suspend fun install(
            source: InstallSource,
            options: InstallOptions
        ): ContainerResult<GuestApp> = withAdmin {
            withContext(ioDispatcher) {
                var tempStaged: File? = null
                try {
                    val apkPath = when (source) {
                        is InstallSource.HostPackage -> {
                            hostPackages.resolveApkPath(source.packageName)
                                ?: return@withContext ContainerResult.Failure(
                                    ContainerError.PackageNotFound(source.packageName)
                                )
                        }
                        is InstallSource.ApkFile -> {
                            if (!File(source.path).exists()) {
                                return@withContext ContainerResult.Failure(
                                    ContainerError.InvalidSource("APK file does not exist: ${source.path}")
                                )
                            }
                            source.path
                        }
                        is InstallSource.ApkUri -> {
                            val staged = stageUriToTempApk(source.uri)
                                ?: return@withContext ContainerResult.Failure(
                                    ContainerError.InvalidSource("Unable to read APK Uri: ${source.uri}")
                                )
                            if (source.uri.scheme != "file") tempStaged = staged
                            staged.absolutePath
                        }
                    }

                    val before = if (source is InstallSource.HostPackage) null else engine.listInstalledPackages(id.value)
                    val res = engine.installPackage(
                        hostPackage = hostPackages.hostPackageName,
                        apkPath = apkPath,
                        replaceExisting = options.replaceExisting,
                        userId = id.value
                    )
                    PersistentLog.i(TAG, "install($source, profile=${id.value}) -> ${res.code} ${res.message}")
                    if (!res.success) {
                        return@withContext ContainerResult.Failure(
                            ContainerError.InstallFailed(res.code, res.message)
                        )
                    }

                    val pkgName = when (source) {
                        is InstallSource.HostPackage -> source.packageName
                        else -> {
                            val after = engine.listInstalledPackages(id.value)
                            (after - before.orEmpty()).firstOrNull()
                                ?: appContext.packageManager.getPackageArchiveInfo(apkPath, 0)?.packageName
                                ?: apkPath
                        }
                    }

                    val entry = hostPackages.resolveAppEntry(pkgName, loadIcon = true)
                    val guest = GuestApp(
                        packageName = pkgName,
                        profileId = id,
                        label = entry.label,
                        icon = entry.icon
                    )
                    _events.tryEmit(ContainerEvent.GuestInstalled(guest))
                    ContainerResult.Success(guest)
                } finally {
                    tempStaged?.delete()
                }
            }
        }

        override suspend fun uninstall(packageName: String): ContainerResult<Unit> =
            withAdmin {
                withContext(ioDispatcher) {
                    runCatching {
                        engine.uninstallPackage(packageName, userId = id.value, reason = "sdk_uninstall")
                    }.fold(
                        onSuccess = {
                            _events.tryEmit(ContainerEvent.GuestUninstalled(packageName, id))
                            ContainerResult.Success(Unit)
                        },
                        onFailure = { ContainerResult.Failure(ContainerError.Internal("uninstall failed", it)) }
                    )
                }
            }

        override suspend fun clearData(packageName: String): ContainerResult<Unit> =
            withAdmin {
                withContext(ioDispatcher) {
                    runCatching {
                        engine.clearData(packageName, userId = id.value)
                    }.fold(
                        onSuccess = { ContainerResult.Success(Unit) },
                        onFailure = { ContainerResult.Failure(ContainerError.Internal("clearData failed", it)) }
                    )
                }
            }

        override suspend fun forceStop(packageName: String): ContainerResult<Unit> =
            withAdmin {
                withContext(ioDispatcher) {
                    runCatching {
                        engine.forceStop(packageName, userId = id.value)
                    }.fold(
                        onSuccess = { ContainerResult.Success(Unit) },
                        onFailure = { ContainerResult.Failure(ContainerError.Internal("forceStop failed", it)) }
                    )
                }
            }

        override suspend fun getLaunchIntent(packageName: String): Intent? {
            if (start() is ContainerResult.Failure) return null
            return withContext(ioDispatcher) {
                engine.getLaunchIntent(packageName, userId = id.value)
            }
        }

        override suspend fun launch(
            packageName: String,
            options: LaunchOptions
        ): ContainerResult<Unit> {
            val intent = getLaunchIntent(packageName)
                ?: return ContainerResult.Failure(ContainerError.PackageNotFound(packageName))
            return launchIntentInternal(packageName, intent, options)
        }

        override suspend fun launchIntent(
            intent: Intent,
            options: LaunchOptions
        ): ContainerResult<Unit> {
            val pkg = intent.`package` ?: intent.component?.packageName ?: "unknown"
            return launchIntentInternal(pkg, intent, options)
        }

        private suspend fun launchIntentInternal(
            packageName: String,
            intent: Intent,
            options: LaunchOptions
        ): ContainerResult<Unit> = withAdmin {
            val code = engine.launchIntent(
                launchIntent = intent,
                userId = id.value,
                launchAssist = options.activityStarter
            )
            if (code >= 0) {
                _events.tryEmit(ContainerEvent.GuestLaunched(packageName, id))
                ContainerResult.Success(Unit)
            } else {
                val err = ContainerError.LaunchFailed(code, "Launch failed with code $code for $packageName")
                _events.tryEmit(ContainerEvent.GuestLaunchFailed(packageName, id, err))
                ContainerResult.Failure(err)
            }
        }
    }

    private companion object {
        private const val TAG = "DefaultContainer"
    }
}
