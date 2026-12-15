package com.ark.vdroid

import android.content.Intent
import android.graphics.drawable.Drawable
import com.ark.vdroid.container.Container
import com.ark.vdroid.container.ContainerResult
import com.ark.vdroid.container.InstallSource
import com.ark.vdroid.container.LaunchOptions
import com.ark.vdroid.container.ProfileScope
import com.ark.vdroid.container.microg.MicroGManager
import com.ark.vdroid.container.microg.MicroGProgress
import com.ark.vdroid.container.microg.MicroGStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class AppEntry(
    val packageName: String,
    val label: String,
    val icon: Drawable? = null
)

data class ShellUiState(
    val engineReady: Boolean = false,
    val loading: Boolean = true,
    val clonedApps: List<AppEntry> = emptyList(),
    val showPicker: Boolean = false,
    val installableApps: List<AppEntry> = emptyList(),
    val microGStatus: MicroGStatus? = null,
    val microGProgress: String? = null,
    val launchingApp: AppEntry? = null
)

/**
 * Deep state-machine module owning shell initialization, cloning, microG setup, and launch flows.
 * [MainActivity] acts as a thin Compose rendering adapter over [state] and [messages].
 */
class ShellController(
    private val container: Container,
    private val profile: ProfileScope,
    private val microG: MicroGManager,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val launchTimeoutMs: Long = 15_000L,
    private val postDispatchTimeoutMs: Long = 5_000L
) {
    private val _state = MutableStateFlow(ShellUiState())
    val state: StateFlow<ShellUiState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val stateOpMutex = Mutex()
    private var initialized = false
    private var launchJob: Job? = null

    suspend fun initialize(
        autoClone: String? = null,
        autoLaunch: String? = null,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ) {
        val shouldInit = stateOpMutex.withLock {
            if (initialized) {
                false
            } else {
                initialized = true
                refreshClonedLocked()
                true
            }
        }
        if (shouldInit) {
            handleIntentExtras(autoClone, autoLaunch, launchAssist)
        }
    }

    suspend fun handleIntentExtras(
        autoClone: String? = null,
        autoLaunch: String? = null,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ) {
        if (!autoClone.isNullOrBlank()) {
            stateOpMutex.withLock {
                when (val res = profile.install(InstallSource.HostPackage(autoClone))) {
                    is ContainerResult.Failure -> _messages.tryEmit("Clone failed: ${res.error.message}")
                    is ContainerResult.Success -> Unit
                }
                refreshClonedLocked()
            }
        }
        if (!autoLaunch.isNullOrBlank()) {
            when (autoLaunch) {
                "install_microg" -> installMicroGSync()
                "install_playstore" -> installHostPlayStoreSync()
                "microg_login" -> launchEngineIntentSync(
                    MicroGManager.googleLoginIntent(),
                    "Login launch failed",
                    launchAssist
                )
                "microg_settings" -> launchEngineIntentSync(
                    MicroGManager.microGSettingsIntent(),
                    "Settings launch failed",
                    launchAssist
                )
                else -> {
                    microG.ensureHostGmsReady()
                    when (val res = profile.launch(autoLaunch, LaunchOptions(launchAssist))) {
                        is ContainerResult.Failure -> _messages.tryEmit("Launch failed: ${res.error.message}")
                        is ContainerResult.Success -> Unit
                    }
                }
            }
        }
    }

    fun refreshCloned() {
        scope.launch {
            stateOpMutex.withLock { refreshClonedLocked() }
        }
    }

    private suspend fun refreshClonedLocked() {
        _state.update { it.copy(loading = true) }
        val started = container.start()
        if (started is ContainerResult.Failure) {
            _state.update { it.copy(loading = false, engineReady = false) }
            _messages.tryEmit("Init error: ${started.error.message}")
            return
        }
        val status = microG.status().getOrNull()
        when (val guestsRes = profile.listGuests(loadIcons = true)) {
            is ContainerResult.Success -> {
                val cloned = guestsRes.value
                    .filter { it.packageName !in MicroGManager.GMS_PACKAGE_SET }
                    .map { AppEntry(it.packageName, it.label, it.icon) }
                _state.update {
                    it.copy(
                        loading = false,
                        engineReady = true,
                        microGStatus = status,
                        clonedApps = cloned
                    )
                }
            }
            is ContainerResult.Failure -> {
                _state.update { it.copy(loading = false, engineReady = true) }
                _messages.tryEmit("Init error: ${guestsRes.error.message}")
            }
        }
    }

    fun openPicker() {
        scope.launch {
            runCatching { container.queryHostPackages(loadIcons = false) }
                .onSuccess { pkgs ->
                    val apps = pkgs.map { AppEntry(it.packageName, it.label, it.icon) }
                    _state.update { it.copy(installableApps = apps, showPicker = true) }
                }
                .onFailure { err ->
                    _messages.tryEmit("Failed to list apps: ${err.message}")
                }
        }
    }

    fun dismissPicker() {
        _state.update { it.copy(showPicker = false, installableApps = emptyList()) }
    }

    fun cloneApp(app: AppEntry) {
        dismissPicker()
        scope.launch {
            stateOpMutex.withLock {
                _state.update { it.copy(loading = true) }
                when (val res = profile.install(InstallSource.HostPackage(app.packageName))) {
                    is ContainerResult.Success -> _messages.tryEmit("Cloned ${app.label}")
                    is ContainerResult.Failure -> _messages.tryEmit("Clone failed: ${res.error.message}")
                }
                refreshClonedLocked()
            }
        }
    }

    fun installMicroG(forceDownload: Boolean = _state.value.microGStatus?.isMicroG == true) {
        scope.launch { installMicroGSync(forceDownload) }
    }

    private suspend fun installMicroGSync(forceDownload: Boolean = false) {
        runMicroGAction(
            failurePrefix = "microG failed",
            successMessage = "microG installed for Google logins"
        ) { onProgress ->
            microG.install(forceDownload = forceDownload, onProgress = onProgress)
        }
    }

    private suspend fun installHostPlayStoreSync() {
        runMicroGAction(
            failurePrefix = "Play Store failed",
            successMessage = null
        ) { onProgress ->
            microG.installHostPlayStore(onProgress = onProgress)
        }
    }

    private suspend fun runMicroGAction(
        failurePrefix: String,
        successMessage: String?,
        action: suspend (onProgress: (MicroGProgress) -> Unit) -> ContainerResult<Unit>
    ) {
        stateOpMutex.withLock {
            val res = action { progress ->
                _state.update { it.copy(microGProgress = progress.message) }
            }
            val updatedStatus = microG.status().getOrNull()
            _state.update { state ->
                state.copy(
                    microGProgress = null,
                    microGStatus = updatedStatus ?: state.microGStatus
                )
            }
            when (res) {
                is ContainerResult.Success -> if (successMessage != null) _messages.tryEmit(successMessage)
                is ContainerResult.Failure -> _messages.tryEmit("$failurePrefix: ${res.error.message}")
            }
        }
    }

    fun launchGoogleLogin(launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            launchEngineIntentSync(
                MicroGManager.googleLoginIntent(),
                "Login launch failed",
                launchAssist
            )
        }
    }

    fun launchMicroGSettings(launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            launchEngineIntentSync(
                MicroGManager.microGSettingsIntent(),
                "Settings launch failed",
                launchAssist
            )
        }
    }

    private suspend fun launchEngineIntentSync(
        intent: Intent,
        errorPrefix: String,
        launchAssist: (suspend (Intent) -> Unit)?
    ) {
        when (val res = profile.launchIntent(intent, LaunchOptions(launchAssist))) {
            is ContainerResult.Failure -> _messages.tryEmit("$errorPrefix: ${res.error.message}")
            is ContainerResult.Success -> Unit
        }
    }

    fun launchApp(app: AppEntry, launchAssist: suspend (Intent) -> Unit) {
        if (_state.value.launchingApp != null) return
        launchJob = scope.launch {
            _state.update { it.copy(launchingApp = app) }
            try {
                val result = withTimeoutOrNull(launchTimeoutMs) {
                    withContext(ioDispatcher) { microG.ensureHostGmsReady() }
                    profile.launch(app.packageName, LaunchOptions(launchAssist))
                }
                when (result) {
                    null -> {
                        _state.update { it.copy(launchingApp = null) }
                        _messages.tryEmit("Launch timed out for ${app.label}")
                    }
                    is ContainerResult.Failure -> {
                        _state.update { it.copy(launchingApp = null) }
                        _messages.tryEmit("Launch failed: ${result.error.message}")
                    }
                    is ContainerResult.Success -> {
                        // Keep launchingApp visible until onHostStopped() fires, with a bounded fallback.
                        delay(postDispatchTimeoutMs)
                        if (_state.value.launchingApp == app) {
                            _state.update { it.copy(launchingApp = null) }
                            _messages.tryEmit("${app.label} did not open — try Stop then Launch")
                        }
                    }
                }
            } catch (ce: CancellationException) {
                _state.update { it.copy(launchingApp = null) }
                throw ce
            }
        }
    }

    fun onHostStopped() {
        launchJob?.cancel()
        launchJob = null
        if (_state.value.launchingApp != null) {
            _state.update { it.copy(launchingApp = null) }
        }
    }

    fun cancelLaunch() {
        launchJob?.cancel()
        launchJob = null
        _state.update { it.copy(launchingApp = null) }
    }

    fun forceStop(app: AppEntry) {
        scope.launch {
            when (val res = profile.forceStop(app.packageName)) {
                is ContainerResult.Success -> _messages.tryEmit("Stopped ${app.label}")
                is ContainerResult.Failure -> _messages.tryEmit("Stop failed: ${res.error.message}")
            }
        }
    }

    fun clearData(app: AppEntry) {
        scope.launch {
            when (val res = profile.clearData(app.packageName)) {
                is ContainerResult.Success -> _messages.tryEmit("Cleared data for ${app.label}")
                is ContainerResult.Failure -> _messages.tryEmit("Clear data failed: ${res.error.message}")
            }
        }
    }

    fun uninstallApp(app: AppEntry) {
        scope.launch {
            stateOpMutex.withLock {
                when (val res = profile.uninstall(app.packageName)) {
                    is ContainerResult.Failure -> _messages.tryEmit("Remove failed: ${res.error.message}")
                    is ContainerResult.Success -> Unit
                }
                refreshClonedLocked()
            }
        }
    }
}
