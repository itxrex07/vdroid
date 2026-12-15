package com.ark.vdroid.waxmoon

import android.content.Intent
import com.ark.vdroid.waxmoon.engine.AppEntry
import com.ark.vdroid.waxmoon.engine.MicroGStatus
import com.ark.vdroid.waxmoon.engine.WaxmoonRepository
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
    private val repo: WaxmoonRepository,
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
                val cloneRes = withContext(ioDispatcher) {
                    runCatching { repo.cloneApp(autoClone) }
                }
                cloneRes.onSuccess { res ->
                    if (!res.success) _messages.tryEmit("Clone failed (${res.code}): ${res.message}")
                }.onFailure { err ->
                    _messages.tryEmit("Clone failed: ${err.message}")
                }
                refreshClonedLocked()
            }
        }
        if (!autoLaunch.isNullOrBlank()) {
            when (autoLaunch) {
                "install_microg" -> installMicroGSync()
                "install_playstore" -> installHostPlayStoreSync()
                "microg_login" -> launchEngineIntentSync(
                    WaxmoonRepository.googleLoginIntent(),
                    "microG Login",
                    "Login launch failed",
                    launchAssist
                )
                "microg_settings" -> launchEngineIntentSync(
                    WaxmoonRepository.microGSettingsIntent(),
                    "microG Settings",
                    "Settings launch failed",
                    launchAssist
                )
                else -> repo.launchApp(autoLaunch, launchAssist = launchAssist)
                    .onFailure { err -> _messages.tryEmit("Launch failed: ${err.message}") }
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
        val result = withContext(ioDispatcher) {
            runCatching {
                val ok = repo.ensureAdminReady()
                val status = repo.getMicroGStatus()
                val cloned = repo.listClonedApps()
                Triple(ok, status, cloned)
            }
        }
        result.onSuccess { (ok, status, cloned) ->
            _state.update {
                it.copy(
                    loading = false,
                    engineReady = ok,
                    microGStatus = status,
                    clonedApps = cloned
                )
            }
        }.onFailure { err ->
            _state.update { it.copy(loading = false) }
            _messages.tryEmit("Init error: ${err.message}")
        }
    }

    fun openPicker() {
        scope.launch {
            val result = withContext(ioDispatcher) {
                runCatching { repo.listInstallableApps() }
            }
            result.onSuccess { apps ->
                _state.update { it.copy(installableApps = apps, showPicker = true) }
            }.onFailure { err ->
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
                val res = withContext(ioDispatcher) {
                    runCatching { repo.cloneApp(app.packageName) }
                }
                res.onSuccess { cloneResult ->
                    _messages.tryEmit(
                        if (cloneResult.success) {
                            "Cloned ${app.label}"
                        } else {
                            "Clone failed (${cloneResult.code}): ${cloneResult.message}"
                        }
                    )
                }.onFailure { err ->
                    _messages.tryEmit("Clone failed: ${err.message}")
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
            repo.installMicroG(forceDownload = forceDownload, onProgress = onProgress)
        }
    }

    private suspend fun installHostPlayStoreSync() {
        runMicroGAction(
            failurePrefix = "Play Store failed",
            successMessage = null
        ) { onProgress ->
            repo.installHostPlayStore(onProgress = onProgress)
        }
    }

    private suspend fun runMicroGAction(
        failurePrefix: String,
        successMessage: String?,
        action: suspend (onProgress: (String) -> Unit) -> Result<Unit>
    ) {
        stateOpMutex.withLock {
            val res = action { msg ->
                _state.update { it.copy(microGProgress = msg) }
            }
            val updatedStatus = withContext(ioDispatcher) {
                runCatching { repo.getMicroGStatus() }.getOrNull()
            }
            _state.update { state ->
                state.copy(
                    microGProgress = null,
                    microGStatus = updatedStatus ?: state.microGStatus
                )
            }
            res.onSuccess {
                if (successMessage != null) _messages.tryEmit(successMessage)
            }.onFailure { err ->
                _messages.tryEmit("$failurePrefix: ${err.message}")
            }
        }
    }

    fun launchGoogleLogin(launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            launchEngineIntentSync(
                WaxmoonRepository.googleLoginIntent(),
                "microG Login",
                "Login launch failed",
                launchAssist
            )
        }
    }

    fun launchMicroGSettings(launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            launchEngineIntentSync(
                WaxmoonRepository.microGSettingsIntent(),
                "microG Settings",
                "Settings launch failed",
                launchAssist
            )
        }
    }

    private suspend fun launchEngineIntentSync(
        intent: Intent,
        label: String,
        errorPrefix: String,
        launchAssist: (suspend (Intent) -> Unit)?
    ) {
        repo.launchIntent(intent, label, launchAssist = launchAssist).onFailure { err ->
            _messages.tryEmit("$errorPrefix: ${err.message}")
        }
    }

    fun launchApp(app: AppEntry, launchAssist: suspend (Intent) -> Unit) {
        if (_state.value.launchingApp != null) return
        launchJob = scope.launch {
            _state.update { it.copy(launchingApp = app) }
            try {
                val result = withTimeoutOrNull(launchTimeoutMs) {
                    repo.launchApp(app.packageName, launchAssist = launchAssist)
                }
                when {
                    result == null -> {
                        _state.update { it.copy(launchingApp = null) }
                        _messages.tryEmit("Launch timed out for ${app.label}")
                    }
                    result.isFailure -> {
                        _state.update { it.copy(launchingApp = null) }
                        _messages.tryEmit("Launch failed: ${result.exceptionOrNull()?.message}")
                    }
                    else -> {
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
            val res = withContext(ioDispatcher) { runCatching { repo.forceStop(app.packageName) } }
            res.onSuccess { _messages.tryEmit("Stopped ${app.label}") }
                .onFailure { err -> _messages.tryEmit("Stop failed: ${err.message}") }
        }
    }

    fun clearData(app: AppEntry) {
        scope.launch {
            val res = withContext(ioDispatcher) { runCatching { repo.clearData(app.packageName) } }
            res.onSuccess { _messages.tryEmit("Cleared data for ${app.label}") }
                .onFailure { err -> _messages.tryEmit("Clear data failed: ${err.message}") }
        }
    }

    fun uninstallApp(app: AppEntry) {
        scope.launch {
            stateOpMutex.withLock {
                val res = withContext(ioDispatcher) { runCatching { repo.uninstallApp(app.packageName) } }
                res.onFailure { err -> _messages.tryEmit("Remove failed: ${err.message}") }
                refreshClonedLocked()
            }
        }
    }
}
