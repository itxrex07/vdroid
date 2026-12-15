# vdroid Container SDK API Reference

## Core SDK (`com.ark.vdroid.container`)

### `ContainerSdk`

Top-level entry point for **Host** integration.

- `fun attachBase(app: Application, config: ContainerConfig = ContainerConfig())`
  Call in `Application.attachBaseContext(base)` right after `super.attachBaseContext(base)`.
- `fun onCreate(app: Application)`
  Call in `Application.onCreate()`.
- `fun isHostMainProcess(context: Context): Boolean`
  Returns `true` only in the **Host** main process (use to guard Host-only initialization).
- `fun isContainerProcess(context: Context): Boolean`
  Returns `true` in `:admin`, `:assist`, `:tool`, `:analyze.*`, and `:proxy.*` processes.
- `fun container(context: Context): Container`
  Returns the singleton `Container` handle.

### `ContainerConfig`

```kotlin
data class ContainerConfig(
    val logger: ContainerLogger = ContainerLogger.Logcat,
    val installCrashHandler: Boolean = false,
    val gmsCompatMode: GmsCompatMode = GmsCompatMode.AUTO,
    val edgeToEdgeGuestFix: Boolean = true,
)
```

- `ContainerLogger.Logcat` (default) or `ContainerLogger.File(maxRetentionHours = 24, mirrorToLogcat = true)`, or a custom `ContainerLogger`.
- `GmsCompatMode`: `AUTO` | `ENABLED` | `DISABLED`.

### `Container`

- `val events: SharedFlow<ContainerEvent>`
- `suspend fun start(): ContainerResult<Unit>` — Idempotently starts `:admin`.
- `fun profile(id: ProfileId = ProfileId.DEFAULT): ProfileScope` — Returns a handle for an isolated **Profile**.
- `suspend fun queryHostPackages(loadIcons: Boolean = false): List<HostPackageInfo>`

### `ProfileScope`

- `val id: ProfileId` (`ProfileId.DEFAULT = ProfileId(0)`)
- `suspend fun listGuests(loadIcons: Boolean = true): ContainerResult<List<GuestApp>>`
- `suspend fun isInstalled(packageName: String): ContainerResult<Boolean>`
- `suspend fun install(source: InstallSource, options: InstallOptions = InstallOptions()): ContainerResult<GuestApp>`
  `InstallSource`: `HostPackage(packageName)` | `ApkFile(path)` | `ApkUri(uri)`
- `suspend fun uninstall(packageName: String): ContainerResult<Unit>`
- `suspend fun clearData(packageName: String): ContainerResult<Unit>`
- `suspend fun forceStop(packageName: String): ContainerResult<Unit>`
- `suspend fun getLaunchIntent(packageName: String): Intent?`
- `suspend fun launch(packageName: String, options: LaunchOptions = LaunchOptions()): ContainerResult<Unit>`
- `suspend fun launchIntent(intent: Intent, options: LaunchOptions = LaunchOptions()): ContainerResult<Unit>`

### `ContainerResult<T>` & `ContainerError`

- `ContainerResult.Success<T>(val value: T)` | `ContainerResult.Failure(val error: ContainerError)`
- Helpers: `isSuccess`, `isFailure`, `getOrNull()`, `errorOrNull()`, `onSuccess { ... }`, `onFailure { ... }`
- `ContainerError`: `AdminUnavailable`, `PackageNotFound`, `InstallFailed`, `LaunchFailed`, `InvalidSource`, `Internal`

### `ContainerEvent`

- `AdminReady`
- `GuestInstalled(guest: GuestApp)`
- `GuestUninstalled(packageName: String, profileId: ProfileId)`
- `GuestLaunched(packageName: String, profileId: ProfileId)`
- `GuestLaunchFailed(packageName: String, profileId: ProfileId, error: ContainerError)`

---

## Optional microG Extension (`com.ark.vdroid.container.microg`)

### `MicroGManager`

Construct directly or via `profile.microG(context)`:

- `suspend fun status(): ContainerResult<MicroGStatus>`
- `suspend fun ensureHostGmsReady(): ContainerResult<Unit>`
- `suspend fun install(forceDownload: Boolean = false, onProgress: (MicroGProgress) -> Unit = {}): ContainerResult<Unit>`
- `suspend fun installHostPlayStore(onProgress: (MicroGProgress) -> Unit = {}): ContainerResult<Unit>`
- `suspend fun launchSettings(options: LaunchOptions = LaunchOptions()): ContainerResult<Unit>`
- `suspend fun launchGoogleLogin(options: LaunchOptions = LaunchOptions()): ContainerResult<Unit>`

### `MicroGFetcher`

Implement `resolveLatestUrls()` and `downloadFile(urlStr, dest, onPct)` to supply custom microG APKs; defaults to `GitHubMicroGFetcher`.
