# vdroid Container SDK Architecture

This document describes the module boundaries, runtime seams, and multi-process architecture of the **vdroid Container SDK**.

## Module Structure

```
vdroid-waxmoon/
├── container/          # Core Android Library AAR (com.ark.vdroid:container)
├── container-microg/   # Optional microG provisioning (com.ark.vdroid:container-microg)
└── app/                # Reference Host application
```

- **`:container`**: Owns the **Container** runtime (`DexWaxmoonEngine`, `EngineBootstrap`, `o.e.d` dex classloading, `vdroid_io` CMake/JNI hooker, `org.waxmoon.play.*` manifest components, `ProxyGuestCompat`, `GmsSignatureSpoof`, `PersistentLog`) behind the public `com.ark.vdroid.container.*` API. Zero UI/Compose dependencies and zero hardcoded network calls.
- **`:container-microg`**: Optional extension built **100% on `:container`'s public `ProfileScope` API**. Owns `MicroGManager`, `MicroGFetcher`, `GitHubMicroGFetcher`, and per-Profile state markers under `<filesDir>/vdroid-microg/`.
- **`:app`**: Thin **Host** reference app (`WaxmoonApplication`, `ShellController`, `MainActivity`).

## Public vs Internal Seams

| Layer | Package / Location | Visibility | Responsibility |
| --- | --- | --- | --- |
| Public SDK | `com.ark.vdroid.container.*` | `public` | `ContainerSdk`, `Container`, `ProfileScope`, `ContainerConfig`, `ContainerResult`, `ContainerEvent` |
| Engine Seam | `com.ark.vdroid.waxmoon.engine.VirtualEngine` | `internal` | Typed interface over `o.e.d` opcodes |
| Runtime Adapter | `com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine` | `internal` | DexClassLoader dispatch + `vdroid_io` JNI `nativeInit` |
| Native Hooker | `container/src/main/cpp/vdroid_io.cpp` | `internal` | AArch64 GOT I/O redirection (`libvdroid_io.so`) |
| Proxy Components | `org.waxmoon.play.*` | Manifest | `:admin`, `:assist`, `:tool`, `:analyze.p0..p19`, `:proxy.p0..p49` |

## Multi-Process Lifecycle

When Android launches a **Guest App**, it spawns a `:proxy.p*` process (or `:admin` / `:analyze.p*` for management/inspection) using the **Host**'s `Application` class:

1. `HostApplication.attachBaseContext(base)` calls `ContainerSdk.attachBase(this, config)`.
   - Captures `app.javaClass.name` and `app.packageName` dynamically so `ProxyGuestCompat` never misidentifies the **Host** `Application` as a **Guest App**.
   - Configures `PersistentLog` and `GmsSignatureSpoof` / `ProxyGuestCompat`.
   - Loads `ext-crypt` + `engine-crypt` via `EngineBootstrap` and initializes `libvdroid_io.so` in `:proxy.*` processes.
2. `HostApplication.onCreate()` calls `ContainerSdk.onCreate(this)`, then returns early if `!ContainerSdk.isHostMainProcess(this)` so Host-only DI, databases, and WorkManager never run inside `:proxy.*` processes.
