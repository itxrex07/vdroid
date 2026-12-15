package com.ark.vdroid.container

import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri

/**
 * Identifier for an isolated **Profile** inside a **Container**.
 *
 * Each Profile maintains separate **Guest App** installations and data directories.
 */
@JvmInline
value class ProfileId(val value: Int) {
    init {
        require(value >= 0) { "ProfileId must be >= 0, got $value" }
    }

    companion object {
        /** The primary default Profile (`0`). */
        val DEFAULT = ProfileId(0)
    }
}

/**
 * Source from which a **Guest App** can be installed into a **Profile**.
 */
sealed interface InstallSource {
    /** Import/clone an app already installed on the **Host** device. */
    data class HostPackage(val packageName: String) : InstallSource

    /** Install an APK (or split APK directory) from a file path on disk. */
    data class ApkFile(val path: String) : InstallSource

    /** Install an APK from a `content://` or `file://` [Uri]. */
    data class ApkUri(val uri: Uri) : InstallSource
}

/**
 * Options controlling **Guest App** installation.
 *
 * @property replaceExisting Whether to replace an existing installation of the same package in the Profile.
 */
data class InstallOptions(
    val replaceExisting: Boolean = true,
)

/**
 * Options controlling **Guest App** launch.
 *
 * @property activityStarter Optional custom activity launcher (e.g., to attach custom transition options).
 */
data class LaunchOptions(
    val activityStarter: (suspend (Intent) -> Unit)? = null,
)

/**
 * Represents a **Guest App** installed in a **Container** **Profile**.
 */
data class GuestApp(
    val packageName: String,
    val profileId: ProfileId,
    val label: String = packageName,
    val icon: Drawable? = null,
)

/**
 * Metadata for an app installed on the **Host** device that can be imported into a **Container**.
 */
data class HostPackageInfo(
    val packageName: String,
    val label: String,
    val icon: Drawable? = null,
)

/**
 * Asynchronous lifecycle events emitted by [Container.events].
 */
sealed interface ContainerEvent {
    data object AdminReady : ContainerEvent
    data class GuestInstalled(val guest: GuestApp) : ContainerEvent
    data class GuestUninstalled(val packageName: String, val profileId: ProfileId) : ContainerEvent
    data class GuestLaunched(val packageName: String, val profileId: ProfileId) : ContainerEvent
    data class GuestLaunchFailed(
        val packageName: String,
        val profileId: ProfileId,
        val error: ContainerError,
    ) : ContainerEvent
}

/**
 * Typed outcome wrapper returned by all fallible [Container] and [ProfileScope] operations.
 */
sealed interface ContainerResult<out T> {
    data class Success<T>(val value: T) : ContainerResult<T>
    data class Failure(val error: ContainerError) : ContainerResult<Nothing>

    val isSuccess: Boolean get() = this is Success
    val isFailure: Boolean get() = this is Failure

    fun getOrNull(): T? = (this as? Success)?.value
    fun errorOrNull(): ContainerError? = (this as? Failure)?.error
}

inline fun <T> ContainerResult<T>.onSuccess(action: (T) -> Unit): ContainerResult<T> {
    if (this is ContainerResult.Success) action(value)
    return this
}

inline fun <T> ContainerResult<T>.onFailure(action: (ContainerError) -> Unit): ContainerResult<T> {
    if (this is ContainerResult.Failure) action(error)
    return this
}

/**
 * Typed error hierarchy for **Container** operations.
 */
sealed interface ContainerError {
    val message: String

    data class AdminUnavailable(
        override val message: String,
        val cause: Throwable? = null,
    ) : ContainerError

    data class PackageNotFound(val packageName: String) : ContainerError {
        override val message: String = "Package not found: $packageName"
    }

    data class InstallFailed(val code: Int, override val message: String) : ContainerError
    data class LaunchFailed(val code: Int, override val message: String) : ContainerError
    data class InvalidSource(override val message: String) : ContainerError
    data class Internal(
        override val message: String,
        val cause: Throwable? = null,
    ) : ContainerError
}
