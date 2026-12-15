# AGENTS.md — vdroidwaxmoon

## Architecture

- **Engine seam**: `VirtualEngine` (`app/src/main/java/com/ark/vdroid/waxmoon/engine/VirtualEngine.kt`) defines the typed interface in front of the obfuscated `o.e.d` runtime. `DexWaxmoonEngine` (`DexWaxmoonEngine.kt`) is the production adapter owning all opcodes, asset decryption, ABI-filtered native extraction, and `vdroid_io` JNI initialization.
- **Repository & microG**: `WaxmoonRepository` owns `GMS_PACKAGES`, APK path resolution, virtual-space package queries, and launch/process-reservation flows. `MicroGManager` depends one-way on `WaxmoonRepository` and `MicroGFetcher`.
- **UI**: `ShellController` (`ShellController.kt`) owns UI state (`StateFlow<ShellUiState>`) and async orchestration; `MainActivity` is a thin Compose adapter.
- **Native I/O hooker**: `app/src/main/cpp/vdroid_io.cpp` (`Java_com_ark_vdroid_waxmoon_engine_DexWaxmoonEngine_nativeInit`).

## Build & Test

```sh
./gradlew testDebugUnitTest assembleDebug
./gradlew installDebug
adb shell am start -n com.ark.vdroid.waxmoon/.MainActivity
```

## Persistent Logs & Debugging

`PersistentLog` (`app/src/main/java/com/ark/vdroid/waxmoon/engine/PersistentLog.kt`) is initialized in `WaxmoonApplication.attachBaseContext` across `:main`, `:admin`, and `:proxy.p*` processes. It writes asynchronously to `<filesDir>/logs/waxmoon-YYYY-MM-DD.log` with a **24-hour TTL** and persists uncaught exceptions.

Read the latest logs from a connected device (debug builds):

```sh
adb shell run-as com.ark.vdroid.waxmoon ls -la files/logs
adb shell run-as com.ark.vdroid.waxmoon cat files/logs/waxmoon-$(date +%Y-%m-%d).log
```

## Agent skills

### Issue tracker

Local markdown files under `.scratch/`. See `docs/agents/issue-tracker.md`.

### Triage labels

Default canonical labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context (`GLOSSARY.md` and `docs/adr/` at the repo root). See `docs/agents/domain.md`.
