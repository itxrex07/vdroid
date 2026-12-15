package com.ark.vdroid.waxmoon

import android.content.Intent
import com.ark.vdroid.waxmoon.engine.AppEntry
import com.ark.vdroid.waxmoon.engine.MicroGManager
import com.ark.vdroid.waxmoon.engine.MicroGStatus
import com.ark.vdroid.waxmoon.engine.WaxmoonRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private val microG: MicroGManager,
    private val scope: CoroutineScope,
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
) {
    private val _state = MutableStateFlow(ShellUiState())
    val state: StateFlow<ShellUiState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    suspend fun initialize(
        autoClone: String? = null,
        autoLaunch: String? = null,
        launchAssist: (suspend (Intent) -> Unit)? = null
    ) {
        refreshClonedSync()
        if (!autoClone.isNullOrBlank()) {
            withContext(ioDispatcher) {
                repo.cloneApp(autoClone)
            }
            refreshClonedSync()
        }
        if (!autoLaunch.isNullOrBlank()) {
            when (autoLaunch) {
                "install_microg" -> installMicroGSync()
                "install_playstore" -> {
                    val res = microG.installHostPlayStore { msg ->
                        _state.update { it.copy(microGProgress = msg) }
                    }
                    val updatedStatus = withContext(ioDispatcher) { microG.getStatus() }
                    _state.update { it.copy(microGProgress = null, microGStatus = updatedStatus) }
                    res.onFailure { err -> _messages.tryEmit("Play Store failed: ${err.message}") }
                }
                "microg_login" -> repo.launchIntent(
                    MicroGManager.googleLoginIntent(),
                    "microG Login",
                    launchAssist = launchAssist
                )
                "microg_settings" -> repo.launchIntent(
                    MicroGManager.settingsIntent(),
                    "microG Settings",
                    launchAssist = launchAssist
                )
                else -> repo.launchApp(autoLaunch, launchAssist = launchAssist)
            }
        }
    }

    fun refreshCloned() {
        scope.launch { refreshClonedSync() }
    }

    private suspend fun refreshClonedSync() {
        _state.update { it.copy(loading = true) }
        val result = withContext(ioDispatcher) {
            runCatching {
                val ok = repo.ensureAdminReady()
                val status = microG.getStatus()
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
            val apps = withContext(ioDispatcher) {
                repo.listInstallableApps()
            }
            _state.update { it.copy(installableApps = apps, showPicker = true) }
        }
    }

    fun dismissPicker() {
        _state.update { it.copy(showPicker = false, installableApps = emptyList()) }
    }

    fun cloneApp(app: AppEntry) {
        dismissPicker()
        scope.launch {
            _state.update { it.copy(loading = true) }
            val res = withContext(ioDispatcher) {
                repo.cloneApp(app.packageName)
            }
            _state.update { it.copy(loading = false) }
            _messages.tryEmit(
                if (res.success) "Cloned ${app.label}" else "Clone failed (${res.code}): ${res.message}"
            )
            refreshClonedSync()
        }
    }

    fun installMicroG() {
        scope.launch { installMicroGSync() }
    }

    private suspend fun installMicroGSync() {
        val res = microG.installMicroG { msg ->
            _state.update { it.copy(microGProgress = msg) }
        }
        val updatedStatus = withContext(ioDispatcher) { microG.getStatus() }
        _state.update { it.copy(microGProgress = null, microGStatus = updatedStatus) }
        res.onSuccess {
            _messages.tryEmit("microG installed for Google logins")
        }.onFailure { err ->
            _messages.tryEmit("microG failed: ${err.message}")
        }
    }

    fun launchGoogleLogin(launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            repo.launchIntent(
                MicroGManager.googleLoginIntent(),
                "microG Login",
                launchAssist = launchAssist
            ).onFailure { err ->
                _messages.tryEmit("Login launch failed: ${err.message}")
            }
        }
    }

    fun launchMicroGSettings(launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            repo.launchIntent(
                MicroGManager.settingsIntent(),
                "microG Settings",
                launchAssist = launchAssist
            ).onFailure { err ->
                _messages.tryEmit("Settings launch failed: ${err.message}")
            }
        }
    }

    fun launchApp(app: AppEntry, launchAssist: suspend (Intent) -> Unit) {
        scope.launch {
            _state.update { it.copy(launchingApp = app) }
            try {
                repo.launchApp(app.packageName, launchAssist = launchAssist)
                    .onSuccess { slot ->
                        _messages.tryEmit("Launched ${app.label} in slot :proxy.p$slot")
                    }
                    .onFailure { err ->
                        _messages.tryEmit("Launch failed: ${err.message}")
                    }
            } finally {
                _state.update { it.copy(launchingApp = null) }
            }
        }
    }

    fun forceStop(app: AppEntry) {
        scope.launch {
            withContext(ioDispatcher) { repo.forceStop(app.packageName) }
            _messages.tryEmit("Stopped ${app.label}")
        }
    }

    fun clearData(app: AppEntry) {
        scope.launch {
            withContext(ioDispatcher) { repo.clearData(app.packageName) }
            _messages.tryEmit("Cleared data for ${app.label}")
        }
    }

    fun uninstallApp(app: AppEntry) {
        scope.launch {
            withContext(ioDispatcher) { repo.uninstallApp(app.packageName) }
            refreshClonedSync()
        }
    }
}
