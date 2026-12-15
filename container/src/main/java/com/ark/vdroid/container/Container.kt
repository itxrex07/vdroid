package com.ark.vdroid.container

import android.content.Intent
import kotlinx.coroutines.flow.SharedFlow

/**
 * Primary handle to the embedded **Container** runtime.
 *
 * Obtain via [ContainerSdk.container].
 */
interface Container {
    /** Broadcast stream of [ContainerEvent]s emitted by runtime operations. */
    val events: SharedFlow<ContainerEvent>

    /**
     * Idempotently starts the Container `:admin` service.
     *
     * Operations on [ProfileScope] invoke this automatically if needed, so calling [start]
     * explicitly is optional (useful for pre-warming).
     */
    suspend fun start(): ContainerResult<Unit>

    /** Returns a handle scoped to an isolated [ProfileId]. */
    fun profile(id: ProfileId = ProfileId.DEFAULT): ProfileScope

    /** Lists launchable applications installed on the **Host** device. */
    suspend fun queryHostPackages(loadIcons: Boolean = false): List<HostPackageInfo>
}

/**
 * **Profile**-scoped operations for managing and launching **Guest Apps**.
 */
interface ProfileScope {
    val id: ProfileId

    /** Lists **Guest Apps** currently installed in this **Profile**. */
    suspend fun listGuests(loadIcons: Boolean = true): ContainerResult<List<GuestApp>>

    /** Returns `true` if [packageName] is installed in this **Profile**. */
    suspend fun isInstalled(packageName: String): ContainerResult<Boolean>

    /** Installs a **Guest App** from [source] into this **Profile**. */
    suspend fun install(
        source: InstallSource,
        options: InstallOptions = InstallOptions(),
    ): ContainerResult<GuestApp>

    /** Uninstalls [packageName] from this **Profile**. */
    suspend fun uninstall(packageName: String): ContainerResult<Unit>

    /** Clears all runtime data for [packageName] in this **Profile**. */
    suspend fun clearData(packageName: String): ContainerResult<Unit>

    /** Force-stops all processes for [packageName] in this **Profile**. */
    suspend fun forceStop(packageName: String): ContainerResult<Unit>

    /** Resolves the launch [Intent] for [packageName] inside this **Profile**, or `null`. */
    suspend fun getLaunchIntent(packageName: String): Intent?

    /** Launches [packageName] inside this **Profile**. */
    suspend fun launch(
        packageName: String,
        options: LaunchOptions = LaunchOptions(),
    ): ContainerResult<Unit>

    /** Launches an arbitrary [Intent] inside this **Profile**. */
    suspend fun launchIntent(
        intent: Intent,
        options: LaunchOptions = LaunchOptions(),
    ): ContainerResult<Unit>
}
